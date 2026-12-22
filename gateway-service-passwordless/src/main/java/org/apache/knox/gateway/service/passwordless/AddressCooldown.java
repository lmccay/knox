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

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.apache.commons.codec.binary.Base64;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

/**
 * Suppresses repeat magic links for the same email address.
 *
 * <p>While an address is in cooldown no new link is issued, so the number of messages a given
 * address can receive is bounded by elapsed time rather than by request volume. This is the
 * control that protects a third party -- the owner of the address -- from being mail-bombed
 * through this endpoint, and it cannot be evaded by rotating source addresses or clients,
 * because the email address is the payload rather than a property of the caller.
 *
 * <p>It also removes a redundancy: while a previously issued link is still valid there is no
 * reason to mint another one.
 *
 * <p>Addresses are never stored. The key is an HMAC of the normalized address under a
 * per-instance random key, so the retained state is not a harvestable list of who uses the
 * system, and entries cannot be probed by an attacker who can guess addresses. The key lives
 * only in memory and is regenerated on restart; a cooldown surviving a restart is not worth
 * persisting a secret for.
 *
 * <p>Entries expire on write. Unlike {@code KnoxIDFArtifactStore} there is deliberately no
 * grace multiplier: the cooldown should lapse exactly when the issued link does, so a user
 * whose link expired can immediately request another.
 */
public class AddressCooldown {

  private static final String HMAC_ALGORITHM = "HmacSHA256";

  private static final SecureRandom SECURE_RANDOM = new SecureRandom();

  /** Marker value; only key presence matters. */
  private static final Boolean PRESENT = Boolean.TRUE;

  private final Cache<String, Boolean> cooldowns;
  private final byte[] hashKey;

  /**
   * @param ttlMillis how long an address stays in cooldown; should equal the link TTL
   */
  public AddressCooldown(final long ttlMillis) {
    this.cooldowns = Caffeine.newBuilder()
        .expireAfterWrite(ttlMillis, TimeUnit.MILLISECONDS)
        .build();
    this.hashKey = new byte[32];
    SECURE_RANDOM.nextBytes(this.hashKey);
  }

  /**
   * Claim the right to send to this address, starting a cooldown if granted.
   *
   * <p>Atomic: of several concurrent requests for the same address, exactly one is granted.
   *
   * @param email the submitted address
   * @return true if a link may be sent; false if the address is already in cooldown
   */
  public boolean tryAcquire(final String email) {
    final String key = hash(normalize(email));
    // asMap() exposes the ConcurrentMap view, so putIfAbsent is the atomic claim. A plain
    // get-then-put would let concurrent requests for one address each send a message.
    return cooldowns.asMap().putIfAbsent(key, PRESENT) == null;
  }

  /**
   * Release an address's cooldown.
   *
   * <p>Called when issuing or delivery failed, so that a transient error does not lock a user
   * out for the whole cooldown window with no link to show for it.
   *
   * @param email the submitted address
   */
  public void release(final String email) {
    cooldowns.invalidate(hash(normalize(email)));
  }

  /**
   * Normalize so that trivial variations map to one entry. Case is folded because the domain
   * is case-insensitive and mail systems in practice treat the local part that way too --
   * treating {@code User@x.com} and {@code user@x.com} as distinct would halve the cooldown's
   * effectiveness for a determined sender.
   */
  static String normalize(final String email) {
    return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
  }

  private String hash(final String value) {
    try {
      final Mac mac = Mac.getInstance(HMAC_ALGORITHM);
      mac.init(new SecretKeySpec(hashKey, HMAC_ALGORITHM));
      return Base64.encodeBase64String(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
    } catch (Exception e) {
      // HmacSHA256 is mandatory on every JRE, so this is unreachable in practice. Failing
      // loudly beats silently degrading to a plaintext key, which would store addresses.
      throw new IllegalStateException("Unable to hash the address for cooldown tracking.", e);
    }
  }

  /** Visible for testing: the number of addresses currently in cooldown. */
  long size() {
    cooldowns.cleanUp();
    return cooldowns.estimatedSize();
  }
}
