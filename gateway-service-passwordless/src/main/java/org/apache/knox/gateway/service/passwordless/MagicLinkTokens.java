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

import org.apache.commons.codec.binary.Base64;

/**
 * Wire encoding for passcode credentials.
 *
 * <p>A passcode travels as {@code Base64(Base64(tokenId) + "::" + Base64(passcode))}. This is
 * the format the token service emits and the federation filter parses, so a magic link must
 * use exactly the same encoding to be accepted.
 */
public final class MagicLinkTokens {

  private static final String SEPARATOR = "::";

  private MagicLinkTokens() {
  }

  /**
   * Encode a token id and passcode into the single value carried on the wire.
   *
   * @param tokenId  the token identifier
   * @param passcode the raw passcode
   * @return the encoded credential
   */
  public static String encodePasscodeField(final String tokenId, final String passcode) {
    final String inner = Base64.encodeBase64String(tokenId.getBytes(StandardCharsets.UTF_8))
        + SEPARATOR
        + Base64.encodeBase64String(passcode.getBytes(StandardCharsets.UTF_8));
    return Base64.encodeBase64String(inner.getBytes(StandardCharsets.UTF_8));
  }
}
