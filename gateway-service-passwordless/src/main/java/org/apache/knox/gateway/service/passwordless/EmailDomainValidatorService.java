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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.StringTokenizer;

import jakarta.servlet.ServletException;

import org.apache.commons.lang3.StringUtils;
import org.apache.knox.gateway.i18n.messages.MessagesFactory;
import org.apache.knox.gateway.service.passwordless.impl.AllowAllDomainValidator;
import org.apache.knox.gateway.service.passwordless.spi.EmailDomainValidator;
import org.apache.knox.gateway.service.passwordless.spi.EmailValidationResult;

/**
 * Discovers {@link EmailDomainValidator} implementations and applies the configured chain.
 *
 * <p>Follows the pre-auth provider's validator-chain shape: implementations are found with
 * {@link ServiceLoader}, keyed by name, and selected by a comma-separated list of names. Every
 * selected validator must accept an address for it to be valid.
 */
public class EmailDomainValidatorService {

  private static final PasswordlessMessages LOG = MessagesFactory.get(PasswordlessMessages.class);

  private final List<EmailDomainValidator> validators = new ArrayList<>();

  /**
   * Resolve and initialize the configured validator chain.
   *
   * @param config the topology service parameters
   * @throws ServletException if a configured validator name has no corresponding
   *         implementation on the classpath, or a validator fails to initialize. Both fail the
   *         deployment rather than silently weakening validation.
   */
  public void init(final Map<String, String> config) throws ServletException {
    final Map<String, EmailDomainValidator> discovered = new LinkedHashMap<>();
    for (EmailDomainValidator validator : ServiceLoader.load(EmailDomainValidator.class)) {
      discovered.put(validator.getName(), validator);
    }

    final String configured = config.get(PasswordlessConstants.DOMAIN_VALIDATORS);
    final List<String> names = parseNames(configured);

    for (String name : names) {
      final EmailDomainValidator validator = discovered.get(name);
      if (validator == null) {
        throw new ServletException("No email domain validator found with name: " + name
            + ". Available validators: " + discovered.keySet());
      }
      try {
        validator.init(config);
      } catch (Exception e) {
        throw new ServletException("Failed to initialize email domain validator: " + name, e);
      }
      validators.add(validator);
    }

    LOG.selectedDomainValidators(String.join(",", names));
  }

  static List<String> parseNames(final String configured) {
    final List<String> names = new ArrayList<>();
    if (StringUtils.isBlank(configured)) {
      names.add(AllowAllDomainValidator.NAME);
      return names;
    }
    final StringTokenizer tokenizer = new StringTokenizer(configured, ";,");
    while (tokenizer.hasMoreTokens()) {
      final String name = tokenizer.nextToken().trim();
      if (!name.isEmpty()) {
        names.add(name);
      }
    }
    if (names.isEmpty()) {
      names.add(AllowAllDomainValidator.NAME);
    }
    return names;
  }

  /**
   * Apply the chain to an address.
   *
   * <p>All validators must return VALID for the address to be accepted. An SSO_ENABLED verdict
   * from any validator wins outright, so a domain that has moved to enterprise SSO is never
   * sent a magic link even if another validator would still accept it. A validator that throws
   * is treated as a rejection -- failing closed, since the alternative is emailing a credential
   * on the strength of a check that did not complete.
   *
   * @param email the submitted address
   * @return the combined verdict, never null
   */
  public EmailValidationResult validate(final String email) {
    EmailValidationResult result = null;
    for (EmailDomainValidator validator : validators) {
      final EmailValidationResult current;
      try {
        current = validator.validate(email);
      } catch (Exception e) {
        LOG.domainValidatorFailed(validator.getName(), e);
        return EmailValidationResult.unknown();
      }
      if (current == null || current.getVerdict() == null) {
        return EmailValidationResult.unknown();
      }
      if (current.isSsoEnabled()) {
        return current;
      }
      if (!current.isValid()) {
        return EmailValidationResult.unknown();
      }
      // Keep the first VALID result, so the principal resolved by the earliest validator in
      // the configured order is the one used.
      if (result == null) {
        result = current;
      }
    }
    return result == null ? EmailValidationResult.unknown() : result;
  }

  public void destroy() {
    for (EmailDomainValidator validator : validators) {
      validator.destroy();
    }
    validators.clear();
  }
}
