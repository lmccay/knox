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
package org.apache.knox.gateway.service.passwordless.impl;

import java.util.Locale;

import org.apache.commons.lang3.StringUtils;

/**
 * Minimal email address handling shared by the built-in validators.
 *
 * <p>This is deliberately not a full RFC 5322 parser. It rejects the shapes that would be
 * unsafe or meaningless downstream -- no {@code @}, multiple {@code @}, an empty local part or
 * domain, whitespace, or control characters -- and leaves anything subtler to a deployment's
 * own validator backed by a real directory.
 */
final class EmailAddresses {

  private EmailAddresses() {
  }

  /**
   * Whether the address is well-formed enough to use.
   *
   * @param email the candidate address
   * @return true if the address has exactly one {@code @}, a non-empty local part and domain,
   *         a dot in the domain, and no whitespace or control characters
   */
  static boolean isWellFormed(final String email) {
    if (StringUtils.isBlank(email)) {
      return false;
    }
    // A CR or LF would allow header injection in a transport that writes the address into a
    // message header, so these are rejected here rather than left to each provider.
    for (int i = 0; i < email.length(); i++) {
      final char c = email.charAt(i);
      if (Character.isWhitespace(c) || Character.isISOControl(c)) {
        return false;
      }
    }
    final int at = email.indexOf('@');
    if (at <= 0 || at != email.lastIndexOf('@') || at == email.length() - 1) {
      return false;
    }
    final String domain = email.substring(at + 1);
    // Require a dot-separated domain with non-empty labels, so "user@localhost" and
    // "user@corp." do not pass.
    final int dot = domain.indexOf('.');
    return dot > 0 && dot != domain.length() - 1 && !domain.contains("..");
  }

  /**
   * The lower-cased domain part of an address.
   *
   * @param email a well-formed address
   * @return the domain, lower-cased, or null if there is no domain part
   */
  static String domainOf(final String email) {
    if (StringUtils.isBlank(email)) {
      return null;
    }
    final int at = email.lastIndexOf('@');
    if (at < 0 || at == email.length() - 1) {
      return null;
    }
    return email.substring(at + 1).toLowerCase(Locale.ROOT);
  }
}
