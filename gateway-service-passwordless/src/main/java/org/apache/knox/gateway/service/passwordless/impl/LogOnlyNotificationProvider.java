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

import java.util.Map;

import org.apache.knox.gateway.i18n.messages.MessagesFactory;
import org.apache.knox.gateway.service.passwordless.PasswordlessMessages;
import org.apache.knox.gateway.service.passwordless.spi.Notification;
import org.apache.knox.gateway.service.passwordless.spi.NotificationProvider;

/**
 * Writes the magic link to the gateway log instead of delivering it.
 *
 * <p>This is the fallback when no other provider is configured, and it makes the flow usable
 * for development and testing without a mail server. It writes a live credential to the log,
 * so it must not be used in production -- the service logs a warning at startup when it is
 * selected.
 *
 * <p>Not registered for {@link java.util.ServiceLoader} discovery: it is instantiated directly
 * as the fallback, so it can never be selected ahead of a real transport.
 */
public class LogOnlyNotificationProvider implements NotificationProvider {

  public static final String NAME = "LogOnly";

  private static final PasswordlessMessages LOG = MessagesFactory.get(PasswordlessMessages.class);

  @Override
  public boolean supportsConfig(final Map<String, String> config) {
    // Never selected by discovery; used only as an explicit fallback.
    return false;
  }

  @Override
  public void send(final Notification notification) {
    LOG.magicLinkNotDelivered("N/A", notification.getExpiresInSeconds(), notification.getMagicLink());
  }

  @Override
  public String getName() {
    return NAME;
  }
}
