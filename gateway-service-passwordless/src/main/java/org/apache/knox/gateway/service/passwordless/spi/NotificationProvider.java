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
package org.apache.knox.gateway.service.passwordless.spi;

import java.util.Map;

import org.apache.knox.gateway.services.security.AliasService;

/**
 * Delivers a {@link Notification} over some transport.
 *
 * <p>Implementations are discovered with {@link java.util.ServiceLoader}. The first one whose
 * {@link #supportsConfig(Map)} accepts the deployment's configuration is used; when none does,
 * a log-only provider is used instead. This mirrors how the HA provider selects a URL manager,
 * and keeps the core module free of any transport dependency -- an SMTP implementation lives in
 * its own module and is only present when deployed.
 *
 * <p>Implementations must be thread-safe: a single instance serves concurrent requests.
 */
public interface NotificationProvider {

  /**
   * Whether this provider is configured for the current deployment. Implementations should key
   * this on the presence of their own required settings, so that an unconfigured provider on
   * the classpath is simply skipped.
   *
   * @param config the topology service parameters, with the {@code passwordless.} prefix intact
   * @return true if this provider should handle delivery
   */
  boolean supportsConfig(Map<String, String> config);

  /**
   * Prepare this provider. Called once, after {@link #supportsConfig(Map)} has selected it and
   * before any call to {@link #send(Notification)}.
   *
   * <p>The {@link AliasService} is supplied so that a provider needing a credential (an SMTP
   * password, an API key) resolves it from the gateway credential store by alias. Transport
   * secrets should never be read from a plaintext topology parameter.
   *
   * @param config       the topology service parameters, with the {@code passwordless.} prefix intact
   * @param aliasService the gateway alias service, for resolving credentials by alias
   * @throws Exception if the provider cannot be configured, which fails the deployment
   */
  default void init(Map<String, String> config, AliasService aliasService) throws Exception {
    // no-op by default
  }

  /** Release any resources held by this provider. */
  default void destroy() {
    // no-op by default
  }

  /**
   * Deliver the notification.
   *
   * @param notification the message to deliver
   * @throws NotificationException if delivery failed
   */
  void send(Notification notification) throws NotificationException;

  /**
   * The name this provider is selected by in configuration. Defaults to the implementing class
   * name.
   */
  default String getName() {
    return getClass().getName();
  }
}
