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

import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.apache.knox.gateway.service.passwordless.PasswordlessConstants;
import org.apache.knox.gateway.service.passwordless.spi.EmailDomainValidator;
import org.apache.knox.gateway.service.passwordless.spi.EmailValidationResult;

/**
 * Validates addresses against operator-configured domain lists.
 *
 * <p>Two lists drive the outcome:
 * <ul>
 *   <li>{@code passwordless.allowed.domains} -- domains permitted to use magic links.</li>
 *   <li>{@code passwordless.sso.domains} -- domains whose organization uses enterprise SSO.
 *       These take precedence, so a domain in both lists never receives a magic link.</li>
 * </ul>
 *
 * <p>With neither list configured every address is rejected. That is deliberate: a validator
 * selected by name but left unconfigured should not silently admit everyone. Use
 * {@link AllowAllDomainValidator} when that is actually intended.
 */
public class ConfiguredDomainValidator implements EmailDomainValidator {

  public static final String NAME = "ConfiguredDomains";

  public static final String ALLOWED_DOMAINS = PasswordlessConstants.PREFIX + "allowed.domains";
  public static final String SSO_DOMAINS = PasswordlessConstants.PREFIX + "sso.domains";

  private Set<String> allowedDomains = Collections.emptySet();
  private Set<String> ssoDomains = Collections.emptySet();

  @Override
  public void init(final Map<String, String> config) {
    allowedDomains = parseDomains(config.get(ALLOWED_DOMAINS));
    ssoDomains = parseDomains(config.get(SSO_DOMAINS));
  }

  static Set<String> parseDomains(final String configured) {
    if (StringUtils.isBlank(configured)) {
      return Collections.emptySet();
    }
    final Set<String> domains = new HashSet<>();
    for (String domain : configured.split(",")) {
      final String trimmed = domain.trim().toLowerCase(Locale.ROOT);
      if (!trimmed.isEmpty()) {
        domains.add(trimmed);
      }
    }
    return Collections.unmodifiableSet(domains);
  }

  @Override
  public EmailValidationResult validate(final String email) {
    if (!EmailAddresses.isWellFormed(email)) {
      return EmailValidationResult.unknown();
    }
    final String domain = EmailAddresses.domainOf(email);
    if (domain == null) {
      return EmailValidationResult.unknown();
    }
    // SSO takes precedence: a domain listed in both must not be sent a magic link.
    if (ssoDomains.contains(domain)) {
      return EmailValidationResult.ssoEnabled();
    }
    return allowedDomains.contains(domain)
        ? EmailValidationResult.valid(email)
        : EmailValidationResult.unknown();
  }

  @Override
  public String getName() {
    return NAME;
  }
}
