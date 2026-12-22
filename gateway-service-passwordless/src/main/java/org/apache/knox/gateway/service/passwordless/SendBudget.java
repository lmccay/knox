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

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Caps the total number of magic links this service will send per hour.
 *
 * <p>The per-address cooldown bounds what a single victim can receive, but it does nothing
 * about an attacker who sprays many distinct addresses: each one passes its own cooldown, and
 * the gateway becomes a bulk mail relay. No limit keyed on the caller can prevent that -- the
 * caller is unauthenticated and its apparent source is attacker-controlled -- so the only
 * effective ceiling is on total outbound volume.
 *
 * <p>Exhausting the budget degrades availability of passwordless sign-in while it lasts. That
 * is the intended trade: an endpoint that sends mail on anonymous request should stop sending
 * rather than keep going without limit. Exhaustion is logged so it can be alarmed on, since
 * reaching it means either an attack or a budget set too low for real traffic.
 *
 * <p>Implemented as a token bucket refilling continuously, which smooths bursts without the
 * cliff edge of a fixed window (where a caller can spend one window's budget and the next
 * back to back). The bucket's capacity is the maximum burst and is configured independently of
 * the hourly refill rate, so a strict sustained ceiling can still absorb a morning cluster of
 * legitimate sign-ins.
 */
public class SendBudget {

  /** Sentinel for an explicitly unlimited budget. */
  public static final int UNLIMITED = -1;

  private final int capacity;
  private final double tokensPerMilli;
  private final Lock lock = new ReentrantLock();

  private double available;
  private long lastRefillNanos;

  /**
   * A budget whose burst size equals its hourly rate.
   *
   * @param perHour maximum sends per hour, or {@link #UNLIMITED} to disable the cap
   */
  public SendBudget(final int perHour) {
    this(perHour, perHour);
  }

  /**
   * A budget with an independent burst size.
   *
   * <p>Separating the two matters at low rates. The refill rate is what caps sustained abuse;
   * the burst only needs to be large enough to absorb a cluster of genuine sign-ins. Tying
   * them together would mean a deployment wanting a strict ceiling (say 6/hour) could only
   * ever serve 6 users back to back, and the seventh would wait ten minutes seeing nothing but
   * the same "check your email" response -- indistinguishable from the feature being broken.
   *
   * @param perHour sustained sends per hour, or {@link #UNLIMITED} to disable the cap
   * @param burst   maximum sends back to back; raised to {@code perHour} if smaller, since a
   *                burst below the hourly rate could never be reached anyway
   */
  public SendBudget(final int perHour, final int burst) {
    if (perHour == UNLIMITED) {
      this.capacity = UNLIMITED;
      this.tokensPerMilli = 0;
      this.available = 0;
    } else {
      if (perHour <= 0) {
        throw new IllegalArgumentException(
            "The send budget must be positive, or UNLIMITED to disable it.");
      }
      if (burst <= 0) {
        throw new IllegalArgumentException("The send budget burst must be positive.");
      }
      this.capacity = Math.max(burst, perHour);
      this.tokensPerMilli = perHour / (double) TimeUnit.HOURS.toMillis(1);
      // Start full, so a gateway restart does not stall legitimate sign-ins.
      this.available = this.capacity;
    }
    this.lastRefillNanos = System.nanoTime();
  }

  /**
   * Attempt to spend one send from the budget.
   *
   * @return true if a link may be sent; false if the budget is exhausted
   */
  public boolean tryAcquire() {
    if (capacity == UNLIMITED) {
      return true;
    }
    lock.lock();
    try {
      refill();
      if (available >= 1.0d) {
        available -= 1.0d;
        return true;
      }
      return false;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Return a previously acquired send to the budget, for when issuing or delivery failed and
   * no message actually went out.
   */
  public void release() {
    if (capacity == UNLIMITED) {
      return;
    }
    lock.lock();
    try {
      available = Math.min(capacity, available + 1.0d);
    } finally {
      lock.unlock();
    }
  }

  /** Caller must hold the lock. */
  private void refill() {
    final long now = System.nanoTime();
    // nanoTime is monotonic, so this is immune to wall-clock adjustments -- which matters for
    // a limiter, since a clock jump backwards would otherwise stall it or a jump forwards
    // would hand out a windfall.
    final long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(now - lastRefillNanos);
    if (elapsedMillis > 0) {
      available = Math.min(capacity, available + elapsedMillis * tokensPerMilli);
      lastRefillNanos = now;
    }
  }

  /** Visible for testing: tokens currently available, after refilling. */
  double availableTokens() {
    if (capacity == UNLIMITED) {
      return Double.POSITIVE_INFINITY;
    }
    lock.lock();
    try {
      refill();
      return available;
    } finally {
      lock.unlock();
    }
  }
}
