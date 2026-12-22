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
package org.apache.knox.gateway.notification.smtp;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

import org.apache.knox.gateway.service.passwordless.spi.Notification;
import org.apache.knox.gateway.services.security.AliasService;
import org.easymock.EasyMock;
import org.junit.Assert;
import org.junit.Test;

public class SmtpNotificationProviderTest {

  private static Map<String, String> baseConfig() {
    final Map<String, String> config = new HashMap<>();
    config.put(SmtpNotificationProvider.HOST, "smtp.example.com");
    config.put(SmtpNotificationProvider.FROM, "no-reply@example.com");
    return config;
  }

  @Test
  public void testSupportsConfigOnlyWhenHostIsSet() {
    final SmtpNotificationProvider provider = new SmtpNotificationProvider();

    Assert.assertTrue(provider.supportsConfig(baseConfig()));
    Assert.assertFalse("Without a host this provider must stand aside for the fallback.",
        provider.supportsConfig(Collections.emptyMap()));
    Assert.assertFalse(provider.supportsConfig(
        Collections.singletonMap(SmtpNotificationProvider.HOST, "   ")));
    Assert.assertFalse(provider.supportsConfig(null));
  }

  @Test
  public void testFromAddressIsRequired() {
    final Map<String, String> config = baseConfig();
    config.remove(SmtpNotificationProvider.FROM);

    try {
      new SmtpNotificationProvider().init(config, null);
      Assert.fail("A sender address must be required rather than guessed.");
    } catch (Exception expected) {
      Assert.assertTrue(expected.getMessage().contains(SmtpNotificationProvider.FROM));
    }
  }

  /**
   * Jakarta Mail defaults both timeouts to infinite. On an unreachable relay that would pin the
   * request thread of an unauthenticated endpoint, so the provider must always set them.
   */
  @Test
  public void testTimeoutsAreAlwaysSet() throws Exception {
    final SmtpNotificationProvider provider = new SmtpNotificationProvider();
    provider.init(baseConfig(), null);

    final Properties props = provider.getSessionProperties();
    Assert.assertEquals(SmtpNotificationProvider.DEFAULT_CONNECTION_TIMEOUT,
        props.getProperty("mail.smtp.connectiontimeout"));
    Assert.assertEquals(SmtpNotificationProvider.DEFAULT_TIMEOUT,
        props.getProperty("mail.smtp.timeout"));
    Assert.assertNotNull("A write timeout is needed too, or a stalled write hangs the thread.",
        props.getProperty("mail.smtp.writetimeout"));
  }

  @Test
  public void testTimeoutsAreConfigurable() throws Exception {
    final Map<String, String> config = baseConfig();
    config.put(SmtpNotificationProvider.CONNECTION_TIMEOUT, "2500");
    config.put(SmtpNotificationProvider.TIMEOUT, "3500");

    final SmtpNotificationProvider provider = new SmtpNotificationProvider();
    provider.init(config, null);

    final Properties props = provider.getSessionProperties();
    Assert.assertEquals("2500", props.getProperty("mail.smtp.connectiontimeout"));
    Assert.assertEquals("3500", props.getProperty("mail.smtp.timeout"));
  }

  /**
   * The connection carries a live login credential, so transport security must be on unless an
   * operator explicitly turns it off.
   */
  @Test
  public void testStartTlsIsEnabledByDefault() throws Exception {
    final SmtpNotificationProvider provider = new SmtpNotificationProvider();
    provider.init(baseConfig(), null);

    Assert.assertEquals("true", provider.getSessionProperties().getProperty("mail.smtp.starttls.enable"));
    Assert.assertEquals("Certificate verification must not be left to Jakarta Mail's permissive default.",
        "true", provider.getSessionProperties().getProperty("mail.smtp.ssl.checkserveridentity"));
  }

  @Test
  public void testStartTlsCanBeDisabledExplicitly() throws Exception {
    final Map<String, String> config = baseConfig();
    config.put(SmtpNotificationProvider.STARTTLS, "false");

    final SmtpNotificationProvider provider = new SmtpNotificationProvider();
    provider.init(config, null);

    Assert.assertEquals("false", provider.getSessionProperties().getProperty("mail.smtp.starttls.enable"));
  }

  /**
   * A username with no alias would otherwise invite adding a plaintext password parameter.
   */
  @Test
  public void testUsernameWithoutPasswordAliasFails() {
    final Map<String, String> config = baseConfig();
    config.put(SmtpNotificationProvider.USERNAME, "mailer");

    try {
      new SmtpNotificationProvider().init(config, null);
      Assert.fail("A username without a password alias must fail.");
    } catch (Exception expected) {
      Assert.assertTrue(expected.getMessage().contains(SmtpNotificationProvider.PASSWORD_ALIAS));
    }
  }

  @Test
  public void testPasswordIsResolvedFromTheAliasService() throws Exception {
    final Map<String, String> config = baseConfig();
    config.put(SmtpNotificationProvider.USERNAME, "mailer");
    config.put(SmtpNotificationProvider.PASSWORD_ALIAS, "smtp.secret");

    final AliasService aliasService = EasyMock.createMock(AliasService.class);
    EasyMock.expect(aliasService.getPasswordFromAliasForGateway("smtp.secret"))
        .andReturn("s3cret".toCharArray()).once();
    EasyMock.replay(aliasService);

    final SmtpNotificationProvider provider = new SmtpNotificationProvider();
    provider.init(config, aliasService);

    // Verifying the interaction is the point: the credential must come from the credential
    // store, never from a topology parameter.
    EasyMock.verify(aliasService);
    Assert.assertEquals("true", provider.getSessionProperties().getProperty("mail.smtp.auth"));
  }

  @Test
  public void testMissingAliasValueFails() throws Exception {
    final Map<String, String> config = baseConfig();
    config.put(SmtpNotificationProvider.USERNAME, "mailer");
    config.put(SmtpNotificationProvider.PASSWORD_ALIAS, "absent.alias");

    final AliasService aliasService = EasyMock.createNiceMock(AliasService.class);
    EasyMock.expect(aliasService.getPasswordFromAliasForGateway("absent.alias"))
        .andReturn(null).anyTimes();
    EasyMock.replay(aliasService);

    try {
      new SmtpNotificationProvider().init(config, aliasService);
      Assert.fail("An alias with no stored credential must fail the deployment.");
    } catch (Exception expected) {
      Assert.assertTrue("The error should name the alias so it can be created.",
          expected.getMessage().contains("absent.alias"));
    }
  }

  @Test
  public void testNoAuthWhenUsernameIsAbsent() throws Exception {
    final SmtpNotificationProvider provider = new SmtpNotificationProvider();
    provider.init(baseConfig(), null);

    Assert.assertNull("Auth must not be requested when no username is configured.",
        provider.getSessionProperties().getProperty("mail.smtp.auth"));
  }

  @Test
  public void testBodyContainsTheLinkAndExpiry() {
    final String link = "https://knox.example.com/gateway/passwordless/api/v1/websso?t=abc";
    final String body = SmtpNotificationProvider.buildBody(
        new Notification("alice@example.com", "Your sign-in link", link, 600));

    Assert.assertTrue("The body must carry the link.", body.contains(link));
    Assert.assertTrue("The body should state the expiry in minutes.", body.contains("10 minute"));
    Assert.assertTrue("The body should say the link is single-use.", body.contains("once"));
  }

  /**
   * A sub-minute TTL should not render as "0 minutes".
   */
  @Test
  public void testBodyRoundsVeryShortExpiryUpToOneMinute() {
    final String body = SmtpNotificationProvider.buildBody(
        new Notification("alice@example.com", "subject", "https://example.com/link", 30));

    Assert.assertTrue(body.contains("1 minute"));
  }

  /**
   * {@code toString} on these types is a tempting thing to log, so neither may expose the link
   * or the recipient.
   */
  @Test
  public void testNotificationToStringOmitsLinkAndRecipient() {
    final Notification notification = new Notification(
        "alice@example.com", "Your sign-in link", "https://example.com/secret-link", 600);

    final String rendered = notification.toString();

    Assert.assertFalse("toString must not leak the magic link.", rendered.contains("secret-link"));
    Assert.assertFalse("toString must not leak the recipient.", rendered.contains("alice@example.com"));
  }
}
