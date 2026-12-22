/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with this
 * work for additional information regarding copyright ownership. The ASF
 * licenses this file to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */
package org.apache.knox.gateway.service.passwordless;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Assert;
import org.junit.Test;

public class SendBudgetTest {

  /**
   * Starting full matters: a gateway restart must not stall legitimate sign-ins while the
   * bucket fills.
   */
  @Test
  public void testBudgetStartsFull() {
    final SendBudget budget = new SendBudget(100);

    Assert.assertEquals(100.0d, budget.availableTokens(), 1.0d);
  }

  @Test
  public void testSendsAreGrantedUpToCapacity() {
    final SendBudget budget = new SendBudget(5);

    for (int i = 1; i <= 5; i++) {
      Assert.assertTrue("Send " + i + " should be within budget.", budget.tryAcquire());
    }
  }

  /**
   * The whole point: once spent, the service stops sending rather than relaying without limit.
   */
  @Test
  public void testExhaustedBudgetRefusesFurtherSends() {
    final SendBudget budget = new SendBudget(3);

    Assert.assertTrue(budget.tryAcquire());
    Assert.assertTrue(budget.tryAcquire());
    Assert.assertTrue(budget.tryAcquire());

    Assert.assertFalse("An exhausted budget must refuse to send.", budget.tryAcquire());
    Assert.assertFalse(budget.tryAcquire());
  }

  @Test
  public void testReleaseReturnsASendToTheBudget() {
    final SendBudget budget = new SendBudget(1);

    Assert.assertTrue(budget.tryAcquire());
    Assert.assertFalse(budget.tryAcquire());

    // A failed delivery sent nothing, so it should not have cost anything.
    budget.release();

    Assert.assertTrue("A released send must be reusable.", budget.tryAcquire());
  }

  @Test
  public void testReleaseCannotExceedCapacity() {
    final SendBudget budget = new SendBudget(2);

    for (int i = 0; i < 10; i++) {
      budget.release();
    }

    Assert.assertEquals("Releases must not inflate the budget beyond its capacity.",
        2.0d, budget.availableTokens(), 0.001d);
  }

  /**
   * Continuous refill is what distinguishes this from a fixed window, where a caller can spend
   * one window's budget and the next back to back.
   */
  @Test
  public void testBudgetRefillsOverTime() throws Exception {
    // 3600/hour == 1/second, so a short sleep should return roughly one token.
    final SendBudget budget = new SendBudget(3600);

    while (budget.tryAcquire()) {
      // drain
    }
    Assert.assertFalse(budget.tryAcquire());

    Thread.sleep(1200);

    Assert.assertTrue("The budget must refill continuously, not in fixed windows.",
        budget.tryAcquire());
  }

  @Test
  public void testUnlimitedBudgetNeverRefuses() {
    final SendBudget budget = new SendBudget(SendBudget.UNLIMITED);

    for (int i = 0; i < 10_000; i++) {
      Assert.assertTrue(budget.tryAcquire());
    }
    Assert.assertTrue(Double.isInfinite(budget.availableTokens()));
  }

  @Test
  public void testUnlimitedBudgetReleaseIsHarmless() {
    final SendBudget budget = new SendBudget(SendBudget.UNLIMITED);

    budget.release();

    Assert.assertTrue(budget.tryAcquire());
  }

  /**
   * A zero budget would wedge the service permanently shut; the resource maps it to the
   * default, but the type itself should reject it rather than accept a useless state.
   */
  @Test(expected = IllegalArgumentException.class)
  public void testZeroCapacityIsRejected() {
    new SendBudget(0);
  }

  /** Only -1 ({@link SendBudget#UNLIMITED}) is a meaningful non-positive budget. */
  @Test(expected = IllegalArgumentException.class)
  public void testNegativeCapacityIsRejected() {
    new SendBudget(-5);
  }

  @Test(expected = IllegalArgumentException.class)
  public void testNonPositiveBurstIsRejected() {
    new SendBudget(10, 0);
  }

  /**
   * The reason the two are separable: a strict sustained ceiling must still absorb a cluster of
   * genuine sign-ins, or real users intermittently see nothing and cannot tell the difference
   * between a rate limit and a broken feature.
   */
  @Test
  public void testBurstIsIndependentOfTheHourlyRate() {
    // 6/hour sustained, but 10 may go out back to back.
    final SendBudget budget = new SendBudget(6, 10);

    int burst = 0;
    while (budget.tryAcquire()) {
      burst++;
    }

    Assert.assertEquals("The burst should be the configured burst, not the hourly rate.",
        10, burst);
  }

  @Test
  public void testBurstDefaultsToTheHourlyRate() {
    final SendBudget budget = new SendBudget(7);

    int burst = 0;
    while (budget.tryAcquire()) {
      burst++;
    }

    Assert.assertEquals("The single-argument form must keep its previous behaviour.", 7, burst);
  }

  /**
   * A burst below the hourly rate is unreachable, since refill would top the bucket up past it
   * anyway. Raising it avoids a configuration that silently means something other than it says.
   */
  @Test
  public void testBurstSmallerThanHourlyRateIsRaised() {
    final SendBudget budget = new SendBudget(20, 5);

    int burst = 0;
    while (budget.tryAcquire()) {
      burst++;
    }

    Assert.assertEquals(20, burst);
  }

  /**
   * The sustained rate, not the burst, is what caps abuse: once the burst is spent, refill
   * proceeds at the hourly rate.
   *
   * <p>Burst must exceed the rate for this to be a meaningful test -- a burst below the rate is
   * raised to it (see {@link #testBurstSmallerThanHourlyRateIsRaised()}).
   */
  @Test
  public void testRefillFollowsTheHourlyRateNotTheBurst() throws Exception {
    // 3600/hour == 1/second sustained, with a burst strictly above the rate so the clamp
    // does not apply.
    final SendBudget budget = new SendBudget(3600, 3602);

    // Drain the full burst.
    int burst = 0;
    while (budget.tryAcquire()) {
      burst++;
    }
    Assert.assertEquals("The burst should be the configured, larger value.", 3602, burst);
    Assert.assertFalse(budget.tryAcquire());

    Thread.sleep(1200);

    Assert.assertTrue("Refill must continue at the hourly rate after the burst is spent.",
        budget.tryAcquire());
  }

  /** Releases must not inflate the bucket past the burst, either. */
  @Test
  public void testReleaseCannotExceedBurst() {
    final SendBudget budget = new SendBudget(6, 10);

    for (int i = 0; i < 50; i++) {
      budget.release();
    }

    Assert.assertEquals(10.0d, budget.availableTokens(), 0.001d);
  }

  /**
   * Under a parallel flood the cap must hold exactly, not approximately -- an off-by-N under
   * contention is how a "limit" becomes a suggestion.
   */
  @Test
  public void testConcurrentAcquiresNeverExceedCapacity() throws Exception {
    final int capacity = 50;
    final int threads = 16;
    final int attemptsPerThread = 20;
    final SendBudget budget = new SendBudget(capacity);

    final CountDownLatch startLine = new CountDownLatch(1);
    final AtomicInteger granted = new AtomicInteger();

    final List<Callable<Void>> workers = new ArrayList<>();
    for (int i = 0; i < threads; i++) {
      workers.add(() -> {
        startLine.await();
        for (int a = 0; a < attemptsPerThread; a++) {
          if (budget.tryAcquire()) {
            granted.incrementAndGet();
          }
        }
        return null;
      });
    }

    final ExecutorService executor = Executors.newFixedThreadPool(threads);
    try {
      final List<Future<Void>> futures = new ArrayList<>();
      for (Callable<Void> worker : workers) {
        futures.add(executor.submit(worker));
      }
      startLine.countDown();
      for (Future<Void> future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }

      // 320 attempts against a capacity of 50. Refill during the run is negligible at this
      // rate (50/hour), so the grant count must not exceed capacity.
      Assert.assertTrue("Granted " + granted.get() + " sends against a capacity of " + capacity
          + "; the cap must hold under contention.", granted.get() <= capacity);
      Assert.assertTrue("The budget should have been substantially consumed.",
          granted.get() >= capacity - 1);
    } finally {
      executor.shutdownNow();
    }
  }
}
