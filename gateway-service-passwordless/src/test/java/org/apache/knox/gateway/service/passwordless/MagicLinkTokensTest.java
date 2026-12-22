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
import java.util.Base64;
import java.util.UUID;

import org.junit.Assert;
import org.junit.Test;

/**
 * The encoding here has to match what the federation filter expects, or a generated link is
 * simply unusable. These tests decode with the same steps the filter performs
 * ({@code JWTFederationFilter.doFilter}: base64-decode, split on "::", base64-decode each half)
 * rather than calling the production encoder in reverse, so an encoding change cannot pass by
 * agreeing with itself.
 */
public class MagicLinkTokensTest {

  private static String decodeBase64(final String value) {
    return new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8);
  }

  @Test
  public void testEncodedFieldDecodesTheWayTheFilterDecodesIt() {
    final String tokenId = UUID.randomUUID().toString();
    final String passcode = UUID.randomUUID().toString();

    final String encoded = MagicLinkTokens.encodePasscodeField(tokenId, passcode);

    final String[] halves = decodeBase64(encoded).split("::");
    Assert.assertEquals("The encoded value must have exactly two '::'-separated parts.",
        2, halves.length);
    Assert.assertEquals(tokenId, decodeBase64(halves[0]));
    Assert.assertEquals(passcode, decodeBase64(halves[1]));
  }

  /**
   * The outer value lands in a URL query parameter, so it must not itself contain characters
   * that would need escaping to survive the trip.
   */
  @Test
  public void testEncodedFieldIsUrlSafeEnoughForAQueryParameter() {
    final String encoded = MagicLinkTokens.encodePasscodeField(
        UUID.randomUUID().toString(), UUID.randomUUID().toString());

    Assert.assertFalse("A raw '&' would truncate the query parameter.", encoded.contains("&"));
    Assert.assertFalse("A raw '?' would be ambiguous in a URL.", encoded.contains("?"));
    Assert.assertFalse("A raw '#' would start a fragment.", encoded.contains("#"));
    Assert.assertFalse("Whitespace would not survive a URL.", encoded.contains(" "));
  }

  @Test
  public void testDistinctInputsProduceDistinctEncodings() {
    final String tokenId = UUID.randomUUID().toString();

    final String first = MagicLinkTokens.encodePasscodeField(tokenId, UUID.randomUUID().toString());
    final String second = MagicLinkTokens.encodePasscodeField(tokenId, UUID.randomUUID().toString());

    Assert.assertNotEquals(first, second);
  }
}
