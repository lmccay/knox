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

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import jakarta.servlet.ServletException;

import org.apache.knox.gateway.service.passwordless.impl.AllowAllDomainValidator;
import org.apache.knox.gateway.service.passwordless.impl.ConfiguredDomainValidator;
import org.apache.knox.gateway.service.passwordless.spi.EmailValidationResult;
import org.junit.Assert;
import org.junit.Test;

public class EmailDomainValidatorServiceTest {

  private static Map<String, String> config(final String... keyValuePairs) {
    final Map<String, String> config = new HashMap<>();
    for (int i = 0; i < keyValuePairs.length; i += 2) {
      config.put(keyValuePairs[i], keyValuePairs[i + 1]);
    }
    return config;
  }

  @Test
  public void testDefaultsToAllowAllWhenUnconfigured() {
    final List<String> names = EmailDomainValidatorService.parseNames(null);
    Assert.assertEquals(Collections.singletonList(AllowAllDomainValidator.NAME), names);
  }

  @Test
  public void testParseNamesSplitsOnCommaAndSemicolon() {
    Assert.assertEquals(Arrays.asList("A", "B", "C"),
        EmailDomainValidatorService.parseNames("A, B;C"));
  }

  @Test
  public void testParseNamesIgnoresBlankEntries() {
    Assert.assertEquals(Arrays.asList("A", "B"),
        EmailDomainValidatorService.parseNames("A,, ,B"));
  }

  @Test
  public void testUnknownValidatorNameFailsDeployment() {
    final EmailDomainValidatorService service = new EmailDomainValidatorService();
    try {
      service.init(config(PasswordlessConstants.DOMAIN_VALIDATORS, "NoSuchValidator"));
      Assert.fail("A validator name with no implementation must fail the deployment rather than "
          + "silently skipping validation.");
    } catch (ServletException expected) {
      Assert.assertTrue("The error should name the missing validator.",
          expected.getMessage().contains("NoSuchValidator"));
    }
  }

  @Test
  public void testAllowAllAcceptsWellFormedAddress() throws Exception {
    final EmailDomainValidatorService service = new EmailDomainValidatorService();
    service.init(config(PasswordlessConstants.DOMAIN_VALIDATORS, AllowAllDomainValidator.NAME));

    final EmailValidationResult result = service.validate("alice@corp.example.com");

    Assert.assertTrue(result.isValid());
    Assert.assertEquals("alice@corp.example.com", result.getPrincipalName());
  }

  @Test
  public void testAllowAllRejectsMalformedAddress() throws Exception {
    final EmailDomainValidatorService service = new EmailDomainValidatorService();
    service.init(config(PasswordlessConstants.DOMAIN_VALIDATORS, AllowAllDomainValidator.NAME));

    Assert.assertFalse(service.validate("not-an-address").isValid());
    Assert.assertFalse(service.validate("two@at@signs.com").isValid());
    Assert.assertFalse(service.validate("@nolocalpart.com").isValid());
    Assert.assertFalse(service.validate("trailing@at.").isValid());
    Assert.assertFalse(service.validate("user@localhost").isValid());
    Assert.assertFalse(service.validate("").isValid());
    Assert.assertFalse(service.validate(null).isValid());
  }

  /**
   * A CR or LF in an address would let a caller inject extra headers into a message built by a
   * transport that writes the address into a header.
   */
  @Test
  public void testAddressWithControlCharactersIsRejected() throws Exception {
    final EmailDomainValidatorService service = new EmailDomainValidatorService();
    service.init(config(PasswordlessConstants.DOMAIN_VALIDATORS, AllowAllDomainValidator.NAME));

    Assert.assertFalse("A newline must not survive validation.",
        service.validate("alice@corp.example.com\nBcc: attacker@evil.example").isValid());
    Assert.assertFalse("A carriage return must not survive validation.",
        service.validate("alice@corp.example.com\rBcc: attacker@evil.example").isValid());
    Assert.assertFalse("Whitespace must not survive validation.",
        service.validate("alice @corp.example.com").isValid());
  }

  @Test
  public void testConfiguredDomainsAcceptsAllowedDomain() throws Exception {
    final EmailDomainValidatorService service = new EmailDomainValidatorService();
    service.init(config(
        PasswordlessConstants.DOMAIN_VALIDATORS, ConfiguredDomainValidator.NAME,
        ConfiguredDomainValidator.ALLOWED_DOMAINS, "corp.example.com, partner.example.org"));

    Assert.assertTrue(service.validate("alice@corp.example.com").isValid());
    Assert.assertTrue("Domain matching must be case-insensitive.",
        service.validate("alice@CORP.EXAMPLE.COM").isValid());
    Assert.assertTrue(service.validate("bob@partner.example.org").isValid());
    Assert.assertFalse(service.validate("eve@elsewhere.example.net").isValid());
  }

  @Test
  public void testConfiguredDomainsRejectsEverythingWhenUnconfigured() throws Exception {
    final EmailDomainValidatorService service = new EmailDomainValidatorService();
    service.init(config(PasswordlessConstants.DOMAIN_VALIDATORS, ConfiguredDomainValidator.NAME));

    Assert.assertFalse("An unconfigured domain list must not admit everyone.",
        service.validate("alice@corp.example.com").isValid());
  }

  @Test
  public void testSsoDomainReportsSsoEnabled() throws Exception {
    final EmailDomainValidatorService service = new EmailDomainValidatorService();
    service.init(config(
        PasswordlessConstants.DOMAIN_VALIDATORS, ConfiguredDomainValidator.NAME,
        ConfiguredDomainValidator.ALLOWED_DOMAINS, "corp.example.com",
        ConfiguredDomainValidator.SSO_DOMAINS, "sso.example.com"));

    final EmailValidationResult result = service.validate("alice@sso.example.com");

    Assert.assertTrue(result.isSsoEnabled());
    Assert.assertFalse(result.isValid());
  }

  /**
   * A domain in both lists must not be sent a magic link: once an organization federates, a
   * link would bypass the controls their IDP enforces.
   */
  @Test
  public void testSsoDomainTakesPrecedenceOverAllowedDomain() throws Exception {
    final EmailDomainValidatorService service = new EmailDomainValidatorService();
    service.init(config(
        PasswordlessConstants.DOMAIN_VALIDATORS, ConfiguredDomainValidator.NAME,
        ConfiguredDomainValidator.ALLOWED_DOMAINS, "both.example.com",
        ConfiguredDomainValidator.SSO_DOMAINS, "both.example.com"));

    Assert.assertTrue("SSO must win when a domain appears in both lists.",
        service.validate("alice@both.example.com").isSsoEnabled());
  }

  /**
   * The chain is AND-combined, so the stricter validator governs.
   */
  @Test
  public void testChainRequiresEveryValidatorToAccept() throws Exception {
    final EmailDomainValidatorService service = new EmailDomainValidatorService();
    service.init(config(
        PasswordlessConstants.DOMAIN_VALIDATORS,
        AllowAllDomainValidator.NAME + ',' + ConfiguredDomainValidator.NAME,
        ConfiguredDomainValidator.ALLOWED_DOMAINS, "corp.example.com"));

    Assert.assertTrue(service.validate("alice@corp.example.com").isValid());
    Assert.assertFalse("AllowAll accepts this, but the configured validator does not.",
        service.validate("eve@elsewhere.example.net").isValid());
  }
}
