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

import java.util.concurrent.TimeUnit;

/**
 * Configuration parameter names and defaults for the passwordless service.
 */
public final class PasswordlessConstants {

  private PasswordlessConstants() {
  }

  /** Prefix shared by every parameter this service reads. */
  public static final String PREFIX = "passwordless.";

  /**
   * Base path of the passwordless REST resources.
   *
   * <p>The {@code passwordless/} service prefix is part of the JAX-RS path, matching how
   * KNOXIDF declares its resources, rather than the KNOXSSO style where the prefix lives only
   * in the route pattern. It has to be here because this service shares a topology with
   * KNOXSSO: a bare {@code api/**} route would collide with KnoxSSO's own.
   *
   * <p>This string is also the request pathInfo, so it is what must appear in the federation
   * provider's {@code jwt.unauthenticated.path.list} -- that list is matched by exact equality,
   * with no globbing. {@link #UNAUTHENTICATED_PATH} exists so the two cannot drift apart.
   */
  public static final String BASE_RESOURCE_PATH = "passwordless/api/v1/magiclink";

  /**
   * The exact pathInfo an unauthenticated caller reaches the initiate endpoint on, and so the
   * value required in {@code jwt.unauthenticated.path.list}.
   *
   * <p>{@code AuthFilterUtils.doesRequestContainUnauthPath} compares this to
   * {@code HttpServletRequest#getPathInfo()} with {@link String#equals}, and pathInfo always
   * carries a leading slash -- hence the prefix here, which {@link #BASE_RESOURCE_PATH} must
   * not have (JAX-RS would resolve it against the servlet root).
   */
  public static final String UNAUTHENTICATED_PATH = '/' + BASE_RESOURCE_PATH;

  /**
   * How long an issued magic link remains valid, in milliseconds. Kept short: the link is a
   * bearer credential that travels through a mail system and a URL.
   */
  public static final String TOKEN_TTL = PREFIX + "token.ttl";
  public static final long DEFAULT_TOKEN_TTL = TimeUnit.MINUTES.toMillis(10);

  /**
   * Absolute URL the user lands on after the link authenticates them. Required: KnoxSSO
   * rejects a request with no original URL, and this value is also checked against the
   * KnoxSSO redirect whitelist on arrival.
   */
  public static final String LANDING_PAGE_URL = PREFIX + "landing.page.url";

  /**
   * Base URL of the KnoxSSO endpoint the link points at, e.g.
   * {@code https://host:8443/gateway/passwordless/api/v1/websso}. Required.
   */
  public static final String LINK_BASE_URL = PREFIX + "link.base.url";

  /**
   * Name of the query parameter carrying the passcode. Must match the federation provider's
   * {@code knox.token.query.param.name}, since that is what reads the credential.
   */
  public static final String LINK_QUERY_PARAM = PREFIX + "link.query.param";
  public static final String DEFAULT_LINK_QUERY_PARAM = "t";

  /** Comma-separated, ordered list of {@code EmailDomainValidator} names to apply. */
  public static final String DOMAIN_VALIDATORS = PREFIX + "domain.validators";

  /** Subject line of the notification. */
  public static final String NOTIFICATION_SUBJECT = PREFIX + "notification.subject";
  public static final String DEFAULT_NOTIFICATION_SUBJECT = "Your sign-in link";

  /**
   * Maximum links sent per hour across the whole service, or -1 for no cap. This is the only
   * limit that constrains an attacker spraying many distinct addresses, since nothing about an
   * unauthenticated caller can be trusted as a rate-limiting key.
   */
  public static final String SEND_BUDGET_PER_HOUR = PREFIX + "send.budget.per.hour";
  public static final int DEFAULT_SEND_BUDGET_PER_HOUR = 500;

  /**
   * Maximum links sent back to back, independent of the hourly rate. Defaults to the hourly
   * rate. Raising it lets a low sustained ceiling still absorb a cluster of genuine sign-ins,
   * which matters because an exhausted budget is indistinguishable, from the user's side, from
   * the feature being broken.
   */
  public static final String SEND_BUDGET_BURST = PREFIX + "send.budget.burst";

  /**
   * How long an address is suppressed after a link is sent to it, in milliseconds. Defaults to
   * the link TTL, so the cooldown lapses exactly when the issued link does.
   */
  public static final String ADDRESS_COOLDOWN = PREFIX + "address.cooldown";
}
