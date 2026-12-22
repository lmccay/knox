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

import java.util.Map;
import java.util.ServiceLoader;

import jakarta.servlet.ServletException;

import org.apache.commons.lang3.StringUtils;
import org.apache.knox.gateway.i18n.messages.MessagesFactory;
import org.apache.knox.gateway.service.passwordless.impl.LogOnlyNotificationProvider;
import org.apache.knox.gateway.service.passwordless.spi.NotificationProvider;
import org.apache.knox.gateway.services.security.AliasService;

/**
 * Selects the {@link NotificationProvider} for a deployment.
 *
 * <p>Follows the HA provider's URL-manager pattern: when a provider is named explicitly it is
 * used; otherwise the first discovered provider that claims the configuration wins; and when
 * none does, delivery falls back to the log. The fallback keeps the core module free of any
 * transport dependency.
 */
public final class NotificationProviderLoader {

  /** Explicitly select a provider by name, bypassing {@code supportsConfig} discovery. */
  public static final String NOTIFICATION_PROVIDER = PasswordlessConstants.PREFIX + "notification.provider";

  private static final PasswordlessMessages LOG = MessagesFactory.get(PasswordlessMessages.class);

  private NotificationProviderLoader() {
  }

  /**
   * Resolve and initialize the provider for this deployment.
   *
   * @param config       the topology service parameters
   * @param aliasService the gateway alias service, passed to the provider for credential lookup
   * @return an initialized provider, never null
   * @throws ServletException if a provider was named explicitly but not found, or the selected
   *         provider failed to initialize. Both fail the deployment rather than silently
   *         downgrading to logging credentials.
   */
  public static NotificationProvider load(final Map<String, String> config,
                                          final AliasService aliasService) throws ServletException {
    final String requested = config.get(NOTIFICATION_PROVIDER);

    NotificationProvider selected = null;
    for (NotificationProvider candidate : ServiceLoader.load(NotificationProvider.class)) {
      if (StringUtils.isNotBlank(requested)) {
        if (requested.equals(candidate.getName())) {
          selected = candidate;
          break;
        }
      } else if (candidate.supportsConfig(config)) {
        selected = candidate;
        break;
      }
    }

    if (selected == null) {
      if (StringUtils.isNotBlank(requested)) {
        // An operator asked for a specific transport. Falling back to the log here would write
        // live credentials to disk while appearing to honour the request.
        throw new ServletException("No notification provider found with name: " + requested);
      }
      LOG.noNotificationProviderConfigured();
      selected = new LogOnlyNotificationProvider();
    }

    try {
      selected.init(config, aliasService);
    } catch (Exception e) {
      throw new ServletException("Failed to initialize notification provider: " + selected.getName(), e);
    }

    LOG.selectedNotificationProvider(selected.getName());
    return selected;
  }
}
