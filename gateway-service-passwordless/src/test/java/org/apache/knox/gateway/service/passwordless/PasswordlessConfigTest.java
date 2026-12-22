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

import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import jakarta.servlet.ServletContext;

import org.easymock.EasyMock;
import org.junit.Assert;
import org.junit.Test;

/**
 * Covers parsing of the topology service parameters, including the abuse-control values an
 * operator is most likely to tune.
 */
public class PasswordlessConfigTest {

  @Test
  public void testTopologyParametersAreReadFromTheServletContext() {
    final Map<String, String> initParams = new HashMap<>();
    initParams.put(PasswordlessConstants.SEND_BUDGET_PER_HOUR, "6");
    initParams.put(PasswordlessConstants.SEND_BUDGET_BURST, "10");
    initParams.put(PasswordlessConstants.LANDING_PAGE_URL, "https://host/landing");
    // Must be ignored: only passwordless.* belongs to this service.
    initParams.put("knox.token.exp.server-managed", "true");

    final ServletContext context = EasyMock.createNiceMock(ServletContext.class);
    final Enumeration<String> names = Collections.enumeration(initParams.keySet());
    EasyMock.expect(context.getInitParameterNames()).andReturn(names).anyTimes();
    for (Map.Entry<String, String> entry : initParams.entrySet()) {
      EasyMock.expect(context.getInitParameter(entry.getKey())).andReturn(entry.getValue()).anyTimes();
    }
    EasyMock.replay(context);

    final Map<String, String> config = PasswordlessResource.readConfig(context);

    Assert.assertEquals("6", config.get(PasswordlessConstants.SEND_BUDGET_PER_HOUR));
    Assert.assertEquals("10", config.get(PasswordlessConstants.SEND_BUDGET_BURST));
    Assert.assertEquals("https://host/landing", config.get(PasswordlessConstants.LANDING_PAGE_URL));
    Assert.assertFalse("Parameters outside the passwordless prefix must not be picked up.",
        config.containsKey("knox.token.exp.server-managed"));
  }

  @Test
  public void testSendBudgetIsConfigurable() {
    Assert.assertEquals(6, PasswordlessResource.parseSendBudget("6"));
    Assert.assertEquals(1, PasswordlessResource.parseSendBudget("1"));
    Assert.assertEquals(25, PasswordlessResource.parseSendBudget(" 25 "));
    Assert.assertEquals(SendBudget.UNLIMITED, PasswordlessResource.parseSendBudget("-1"));
  }

  @Test
  public void testSendBudgetFallsBackOnInvalidValues() {
    final int fallback = PasswordlessConstants.DEFAULT_SEND_BUDGET_PER_HOUR;

    Assert.assertEquals(fallback, PasswordlessResource.parseSendBudget(null));
    Assert.assertEquals(fallback, PasswordlessResource.parseSendBudget(""));
    Assert.assertEquals("A zero budget would wedge the service shut.",
        fallback, PasswordlessResource.parseSendBudget("0"));
    Assert.assertEquals(fallback, PasswordlessResource.parseSendBudget("-7"));
    Assert.assertEquals(fallback, PasswordlessResource.parseSendBudget("not-a-number"));
  }

  @Test
  public void testSendBudgetBurstDefaultsToTheHourlyRate() {
    Assert.assertEquals(6, PasswordlessResource.parseSendBudgetBurst(null, 6));
    Assert.assertEquals(6, PasswordlessResource.parseSendBudgetBurst("", 6));
    Assert.assertEquals("An invalid burst should fall back to the rate, not the global default.",
        6, PasswordlessResource.parseSendBudgetBurst("bogus", 6));
    Assert.assertEquals(6, PasswordlessResource.parseSendBudgetBurst("0", 6));
  }

  @Test
  public void testSendBudgetBurstIsConfigurable() {
    Assert.assertEquals(10, PasswordlessResource.parseSendBudgetBurst("10", 6));
    Assert.assertEquals(10, PasswordlessResource.parseSendBudgetBurst(" 10 ", 6));
  }

  @Test
  public void testSendBudgetBurstIsIgnoredWhenUnlimited() {
    Assert.assertEquals(SendBudget.UNLIMITED,
        PasswordlessResource.parseSendBudgetBurst("10", SendBudget.UNLIMITED));
  }

  @Test
  public void testAddressCooldownDefaultsToTheLinkTtl() {
    final long ttl = TimeUnit.MINUTES.toMillis(10);

    Assert.assertEquals("The cooldown should lapse exactly as the issued link expires.",
        ttl, PasswordlessResource.parseAddressCooldown(null, ttl));
    Assert.assertEquals(ttl, PasswordlessResource.parseAddressCooldown("", ttl));
    Assert.assertEquals(ttl, PasswordlessResource.parseAddressCooldown("0", ttl));
    Assert.assertEquals(ttl, PasswordlessResource.parseAddressCooldown("bogus", ttl));
  }

  @Test
  public void testAddressCooldownIsConfigurable() {
    final long ttl = TimeUnit.MINUTES.toMillis(10);

    Assert.assertEquals(900_000L, PasswordlessResource.parseAddressCooldown("900000", ttl));
  }

  @Test
  public void testTokenTtlFallsBackOnInvalidValues() {
    final long fallback = PasswordlessConstants.DEFAULT_TOKEN_TTL;

    Assert.assertEquals(fallback, PasswordlessResource.parseTokenTTL(null));
    Assert.assertEquals(fallback, PasswordlessResource.parseTokenTTL("0"));
    Assert.assertEquals("A negative TTL would mint an already-expired credential.",
        fallback, PasswordlessResource.parseTokenTTL("-1"));
    Assert.assertEquals(fallback, PasswordlessResource.parseTokenTTL("bogus"));
    Assert.assertEquals(300_000L, PasswordlessResource.parseTokenTTL("300000"));
  }
}
