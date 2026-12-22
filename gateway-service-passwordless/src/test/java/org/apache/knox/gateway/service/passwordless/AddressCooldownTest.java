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

import org.junit.Assert;
import org.junit.Test;

public class AddressCooldownTest {

  private static final long TTL = TimeUnit.MINUTES.toMillis(10);

  @Test
  public void testFirstRequestForAnAddressIsGranted() {
    final AddressCooldown cooldown = new AddressCooldown(TTL);

    Assert.assertTrue(cooldown.tryAcquire("alice@corp.example.com"));
  }

  /**
   * The point of the control: a second request while a link is still valid sends nothing.
   */
  @Test
  public void testSecondRequestForTheSameAddressIsSuppressed() {
    final AddressCooldown cooldown = new AddressCooldown(TTL);

    Assert.assertTrue(cooldown.tryAcquire("alice@corp.example.com"));
    Assert.assertFalse("A repeat request must not produce a second link.",
        cooldown.tryAcquire("alice@corp.example.com"));
    Assert.assertFalse(cooldown.tryAcquire("alice@corp.example.com"));
  }

  @Test
  public void testDistinctAddressesAreIndependent() {
    final AddressCooldown cooldown = new AddressCooldown(TTL);

    Assert.assertTrue(cooldown.tryAcquire("alice@corp.example.com"));
    Assert.assertTrue("One address in cooldown must not block another.",
        cooldown.tryAcquire("bob@corp.example.com"));
  }

  /**
   * Case and surrounding whitespace must not open a second slot, or the cooldown is trivially
   * defeated by re-submitting the same address differently cased.
   */
  @Test
  public void testAddressNormalizationPreventsTrivialBypass() {
    final AddressCooldown cooldown = new AddressCooldown(TTL);

    Assert.assertTrue(cooldown.tryAcquire("alice@corp.example.com"));
    Assert.assertFalse("Case must not bypass the cooldown.",
        cooldown.tryAcquire("Alice@Corp.Example.COM"));
    Assert.assertFalse("Whitespace must not bypass the cooldown.",
        cooldown.tryAcquire("  alice@corp.example.com  "));
    Assert.assertFalse(cooldown.tryAcquire("ALICE@CORP.EXAMPLE.COM"));
  }

  @Test
  public void testReleaseAllowsAnImmediateRetry() {
    final AddressCooldown cooldown = new AddressCooldown(TTL);

    Assert.assertTrue(cooldown.tryAcquire("alice@corp.example.com"));
    // A failed send releases the slot, so the user is not locked out with no link in hand.
    cooldown.release("alice@corp.example.com");

    Assert.assertTrue("After a release the address must be requestable again.",
        cooldown.tryAcquire("alice@corp.example.com"));
  }

  @Test
  public void testCooldownLapsesAfterTtl() throws Exception {
    final AddressCooldown cooldown = new AddressCooldown(50);

    Assert.assertTrue(cooldown.tryAcquire("alice@corp.example.com"));
    Assert.assertFalse(cooldown.tryAcquire("alice@corp.example.com"));

    // Expiry is by write time, so once it passes the address frees up on its own.
    Thread.sleep(150);

    Assert.assertTrue("A lapsed cooldown must let the address through again.",
        cooldown.tryAcquire("alice@corp.example.com"));
  }

  /**
   * The realistic attack is parallel, not sequential. A get-then-put implementation would let
   * several concurrent requests each send a message to the same victim.
   */
  @Test
  public void testConcurrentRequestsForOneAddressGrantExactlyOne() throws Exception {
    final AddressCooldown cooldown = new AddressCooldown(TTL);
    final int threads = 16;
    final CountDownLatch startLine = new CountDownLatch(1);

    final List<Callable<Boolean>> attempts = new ArrayList<>();
    for (int i = 0; i < threads; i++) {
      attempts.add(() -> {
        startLine.await();
        return cooldown.tryAcquire("victim@corp.example.com");
      });
    }

    final ExecutorService executor = Executors.newFixedThreadPool(threads);
    try {
      final List<Future<Boolean>> futures = new ArrayList<>();
      for (Callable<Boolean> attempt : attempts) {
        futures.add(executor.submit(attempt));
      }
      startLine.countDown();

      int granted = 0;
      for (Future<Boolean> future : futures) {
        if (Boolean.TRUE.equals(future.get(30, TimeUnit.SECONDS))) {
          granted++;
        }
      }

      Assert.assertEquals("Exactly one of N concurrent requests for an address may send.",
          1, granted);
    } finally {
      executor.shutdownNow();
    }
  }

  /**
   * A flood at one address must not evict other addresses' cooldowns, which would turn a
   * single-victim attack into a way to clear the suppression protecting everyone else.
   */
  @Test
  public void testManyAddressesAreTrackedIndependently() {
    final AddressCooldown cooldown = new AddressCooldown(TTL);

    for (int i = 0; i < 500; i++) {
      Assert.assertTrue(cooldown.tryAcquire("user" + i + "@corp.example.com"));
    }
    // Re-check an early entry: it must still be suppressed.
    Assert.assertFalse("An early address must stay in cooldown after many others are added.",
        cooldown.tryAcquire("user0@corp.example.com"));
  }

  @Test
  public void testNullAndBlankAddressesDoNotThrow() {
    final AddressCooldown cooldown = new AddressCooldown(TTL);

    // The resource rejects these before reaching here, but the control must not be the thing
    // that turns a malformed input into a 500.
    Assert.assertTrue(cooldown.tryAcquire(null));
    Assert.assertFalse("Null normalizes to a single slot, like any other address.",
        cooldown.tryAcquire(null));
    cooldown.release(null);
  }

  @Test
  public void testNormalizeFoldsCaseAndTrims() {
    Assert.assertEquals("alice@corp.example.com",
        AddressCooldown.normalize("  Alice@Corp.Example.COM  "));
    Assert.assertEquals("", AddressCooldown.normalize(null));
    Assert.assertEquals("", AddressCooldown.normalize("   "));
  }
}
