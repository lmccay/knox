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
import java.util.HashMap;
import java.util.Map;

import jakarta.servlet.ServletException;

import org.apache.knox.gateway.service.passwordless.impl.LogOnlyNotificationProvider;
import org.apache.knox.gateway.service.passwordless.spi.NotificationProvider;
import org.junit.Assert;
import org.junit.Test;

public class NotificationProviderLoaderTest {

  /**
   * With nothing configured, delivery must still resolve to something -- the log-only fallback
   * keeps the flow usable in development without pulling a transport into the core module.
   */
  @Test
  public void testFallsBackToLogOnlyWhenNothingConfigured() throws Exception {
    final NotificationProvider provider =
        NotificationProviderLoader.load(Collections.emptyMap(), null);

    Assert.assertEquals(LogOnlyNotificationProvider.NAME, provider.getName());
  }

  /**
   * Falling back to the log when an operator explicitly named a transport would write live
   * credentials to disk while appearing to honour the request, so it must fail instead.
   */
  @Test
  public void testExplicitlyNamedProviderNotFoundFailsDeployment() {
    final Map<String, String> config = new HashMap<>();
    config.put(NotificationProviderLoader.NOTIFICATION_PROVIDER, "NoSuchTransport");

    try {
      NotificationProviderLoader.load(config, null);
      Assert.fail("A named provider that is not on the classpath must fail the deployment.");
    } catch (ServletException expected) {
      Assert.assertTrue("The error should name the missing provider.",
          expected.getMessage().contains("NoSuchTransport"));
    }
  }

  /**
   * The log-only provider must never win discovery -- it is only ever an explicit fallback.
   */
  @Test
  public void testLogOnlyProviderNeverClaimsConfiguration() {
    final Map<String, String> config = new HashMap<>();
    config.put("passwordless.smtp.host", "smtp.example.com");

    Assert.assertFalse(new LogOnlyNotificationProvider().supportsConfig(config));
    Assert.assertFalse(new LogOnlyNotificationProvider().supportsConfig(Collections.emptyMap()));
  }
}
