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

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import org.apache.commons.lang3.StringUtils;
import org.apache.knox.gateway.config.GatewayConfig;
import org.apache.knox.gateway.i18n.messages.MessagesFactory;
import org.apache.knox.gateway.service.passwordless.spi.EmailValidationResult;
import org.apache.knox.gateway.service.passwordless.spi.Notification;
import org.apache.knox.gateway.service.passwordless.spi.NotificationException;
import org.apache.knox.gateway.service.passwordless.spi.NotificationProvider;
import org.apache.knox.gateway.services.GatewayServices;
import org.apache.knox.gateway.services.ServiceType;
import org.apache.knox.gateway.services.security.AliasService;
import org.apache.knox.gateway.services.security.AliasServiceException;
import org.apache.knox.gateway.services.security.token.TokenMetadata;
import org.apache.knox.gateway.services.security.token.TokenStateService;
import org.apache.knox.gateway.services.security.token.impl.TokenMAC;
import org.apache.knox.gateway.util.Tokens;

/**
 * Issues single-use "magic link" credentials for passwordless login.
 *
 * <p>A caller submits an email address; if a configured {@link org.apache.knox.gateway.service.passwordless.spi.EmailDomainValidator}
 * accepts it, this resource mints a short-lived, one-time-use passcode token and hands a link
 * containing it to the configured {@link NotificationProvider}. The link points at the KnoxSSO
 * endpoint of this topology, which is fronted by {@code JWTProvider}: that filter validates and
 * consumes the passcode, establishes the Subject, and KnoxSSO then issues its usual cookie.
 * Nothing in this resource handles redemption.
 *
 * <p>Two properties of the response matter for security. It is identical for every outcome --
 * accepted, unrecognized, SSO-enabled, or a delivery failure -- so that the endpoint cannot be
 * used to test whether an address exists. And it never contains the link, which is a bearer
 * credential and only ever leaves via the notification provider.
 */
@Path(PasswordlessConstants.BASE_RESOURCE_PATH)
public class PasswordlessResource {

  private static final PasswordlessMessages LOG = MessagesFactory.get(PasswordlessMessages.class);

  /**
   * The single response body for every outcome. Phrased so that it asserts nothing about
   * whether the address was recognized.
   */
  private static final String UNIFORM_RESPONSE =
      "{ \"status\" : \"accepted\", \"message\" : \"If the address is eligible for sign-in, a link has been sent to it.\" }";

  @Context
  private HttpServletRequest request;

  @Context
  private ServletContext context;

  private EmailDomainValidatorService validatorService;
  private NotificationProvider notificationProvider;
  private TokenStateService tokenStateService;
  private TokenMAC tokenMAC;
  private AddressCooldown addressCooldown;
  private SendBudget sendBudget;
  private int sendBudgetPerHour;

  private String topologyName;
  private String landingPageUrl;
  private String linkBaseUrl;
  private String linkQueryParam;
  private String notificationSubject;
  private long tokenTTL = PasswordlessConstants.DEFAULT_TOKEN_TTL;

  @PostConstruct
  public void init() throws ServletException, AliasServiceException {
    final Map<String, String> config = readConfig(context);

    final GatewayServices services =
        (GatewayServices) context.getAttribute(GatewayServices.GATEWAY_SERVICES_ATTRIBUTE);
    if (services == null) {
      throw new ServletException("Gateway services are not available.");
    }

    tokenStateService = services.getService(ServiceType.TOKEN_STATE_SERVICE);
    if (tokenStateService == null) {
      // Without server-managed token state there is nowhere to persist the passcode hash, and
      // nothing able to consume the token on redemption -- so single use could not be enforced.
      throw new ServletException("The passwordless service requires a token state service. "
          + "Enable server-managed token state (" + TokenStateService.CONFIG_SERVER_MANAGED + ") for this topology.");
    }

    topologyName = (String) context.getAttribute("org.apache.knox.gateway.gateway.cluster");

    landingPageUrl = config.get(PasswordlessConstants.LANDING_PAGE_URL);
    if (StringUtils.isBlank(landingPageUrl)) {
      // KnoxSSO rejects a request without an original URL, so a link built without one would
      // always fail at redemption. Fail at deployment instead.
      throw new ServletException(PasswordlessConstants.LANDING_PAGE_URL + " is required.");
    }

    linkBaseUrl = config.get(PasswordlessConstants.LINK_BASE_URL);
    if (StringUtils.isBlank(linkBaseUrl)) {
      throw new ServletException(PasswordlessConstants.LINK_BASE_URL + " is required.");
    }

    linkQueryParam = config.getOrDefault(PasswordlessConstants.LINK_QUERY_PARAM,
        PasswordlessConstants.DEFAULT_LINK_QUERY_PARAM);
    notificationSubject = config.getOrDefault(PasswordlessConstants.NOTIFICATION_SUBJECT,
        PasswordlessConstants.DEFAULT_NOTIFICATION_SUBJECT);
    tokenTTL = parseTokenTTL(config.get(PasswordlessConstants.TOKEN_TTL));

    final AliasService aliasService = services.getService(ServiceType.ALIAS_SERVICE);
    if (aliasService == null) {
      throw new ServletException("The passwordless service requires the alias service.");
    }

    sendBudgetPerHour = parseSendBudget(config.get(PasswordlessConstants.SEND_BUDGET_PER_HOUR));
    final int sendBudgetBurst =
        parseSendBudgetBurst(config.get(PasswordlessConstants.SEND_BUDGET_BURST), sendBudgetPerHour);
    sendBudget = new SendBudget(sendBudgetPerHour, sendBudgetBurst);
    if (sendBudgetPerHour == SendBudget.UNLIMITED) {
      LOG.sendBudgetUnlimited(topologyName);
    } else {
      LOG.sendBudgetConfigured(topologyName, sendBudgetPerHour, sendBudgetBurst);
    }
    addressCooldown = new AddressCooldown(
        parseAddressCooldown(config.get(PasswordlessConstants.ADDRESS_COOLDOWN), tokenTTL));

    validatorService = new EmailDomainValidatorService();
    validatorService.init(config);
    notificationProvider = NotificationProviderLoader.load(config, aliasService);
    tokenMAC = createTokenMAC(aliasService, context);
  }

  @PreDestroy
  public void destroy() {
    if (validatorService != null) {
      validatorService.destroy();
    }
    if (notificationProvider != null) {
      notificationProvider.destroy();
    }
  }

  static Map<String, String> readConfig(final ServletContext context) {
    final Map<String, String> config = new HashMap<>();
    final Enumeration<String> names = context.getInitParameterNames();
    if (names != null) {
      while (names.hasMoreElements()) {
        final String name = names.nextElement();
        if (name != null && name.startsWith(PasswordlessConstants.PREFIX)) {
          config.put(name, context.getInitParameter(name));
        }
      }
    }
    return config;
  }

  static long parseTokenTTL(final String configured) {
    if (StringUtils.isBlank(configured)) {
      return PasswordlessConstants.DEFAULT_TOKEN_TTL;
    }
    try {
      final long ttl = Long.parseLong(configured);
      // A non-positive TTL would mint a credential that is already expired, or never expires.
      if (ttl <= 0) {
        LOG.invalidTokenTTL(configured);
        return PasswordlessConstants.DEFAULT_TOKEN_TTL;
      }
      return ttl;
    } catch (NumberFormatException e) {
      LOG.invalidTokenTTL(configured);
      return PasswordlessConstants.DEFAULT_TOKEN_TTL;
    }
  }

  static int parseSendBudget(final String configured) {
    if (StringUtils.isBlank(configured)) {
      return PasswordlessConstants.DEFAULT_SEND_BUDGET_PER_HOUR;
    }
    try {
      final int budget = Integer.parseInt(configured.trim());
      if (budget == SendBudget.UNLIMITED || budget > 0) {
        return budget;
      }
      // 0 would wedge the service shut; anything below -1 is meaningless.
      LOG.invalidSendBudget(configured);
      return PasswordlessConstants.DEFAULT_SEND_BUDGET_PER_HOUR;
    } catch (NumberFormatException e) {
      LOG.invalidSendBudget(configured);
      return PasswordlessConstants.DEFAULT_SEND_BUDGET_PER_HOUR;
    }
  }

  static int parseSendBudgetBurst(final String configured, final int perHour) {
    if (perHour == SendBudget.UNLIMITED) {
      // Burst is meaningless without a cap; SendBudget ignores it in this case.
      return SendBudget.UNLIMITED;
    }
    if (StringUtils.isBlank(configured)) {
      // Default to the hourly rate, preserving the single-parameter behaviour.
      return perHour;
    }
    try {
      final int burst = Integer.parseInt(configured.trim());
      if (burst <= 0) {
        LOG.invalidSendBudgetBurst(configured);
        return perHour;
      }
      return burst;
    } catch (NumberFormatException e) {
      LOG.invalidSendBudgetBurst(configured);
      return perHour;
    }
  }

  static long parseAddressCooldown(final String configured, final long tokenTTL) {
    if (StringUtils.isBlank(configured)) {
      // Defaulting to the link TTL means the cooldown lapses exactly as the link expires.
      return tokenTTL;
    }
    try {
      final long cooldown = Long.parseLong(configured.trim());
      if (cooldown <= 0) {
        LOG.invalidAddressCooldown(configured);
        return tokenTTL;
      }
      return cooldown;
    } catch (NumberFormatException e) {
      LOG.invalidAddressCooldown(configured);
      return tokenTTL;
    }
  }

  /**
   * Build the MAC used to hash passcodes, from the same gateway-wide key and algorithm the
   * token service and the federation filter use. The key is provisioned by the token service;
   * if it is absent, passcodes hashed here could not be verified at redemption.
   */
  private TokenMAC createTokenMAC(final AliasService aliasService, final ServletContext servletContext)
      throws ServletException, AliasServiceException {
    final char[] hashKey =
        aliasService.getPasswordFromAliasForGateway(TokenMAC.KNOX_TOKEN_HASH_KEY_ALIAS_NAME);
    if (hashKey == null) {
      throw new ServletException("Missing the " + TokenMAC.KNOX_TOKEN_HASH_KEY_ALIAS_NAME
          + " gateway alias, which is required to hash magic link passcodes.");
    }
    final GatewayConfig gatewayConfig =
        (GatewayConfig) servletContext.getAttribute(GatewayConfig.GATEWAY_CONFIG_ATTRIBUTE);
    final String algorithm = gatewayConfig == null
        ? "HmacSHA256" : gatewayConfig.getKnoxTokenHashAlgorithm();
    try {
      return new TokenMAC(algorithm, hashKey);
    } catch (Exception e) {
      throw new ServletException("Unable to initialize the passcode MAC.", e);
    }
  }

  @POST
  @Consumes({MediaType.APPLICATION_FORM_URLENCODED})
  @Produces({MediaType.APPLICATION_JSON})
  public Response requestMagicLink(@FormParam("email") final String email) {
    final String submitted = email == null ? null : email.trim();
    if (StringUtils.isBlank(submitted)) {
      LOG.missingEmailAddress();
      // Still the uniform response: a distinguishable error here would make the endpoint a
      // probe for which inputs are well-formed.
      return uniformResponse();
    }

    final EmailValidationResult result = validatorService.validate(submitted);

    if (result.isSsoEnabled()) {
      LOG.ssoEnabledOrganization(topologyName);
      return uniformResponse();
    }
    if (!result.isValid()) {
      LOG.addressNotRecognized(topologyName);
      return uniformResponse();
    }

    // Abuse controls run only once the address is known to be valid, so that an invalid
    // address cannot consume budget or occupy a cooldown slot on a real user's behalf.
    //
    // Cooldown first: it is the cheaper check and the one that protects the address owner.
    // Taking it before the budget also means a flood aimed at one victim cannot drain the
    // global budget and deny sign-in to everyone else.
    if (!addressCooldown.tryAcquire(submitted)) {
      LOG.addressInCooldown(topologyName);
      return uniformResponse();
    }

    if (!sendBudget.tryAcquire()) {
      LOG.sendBudgetExhausted(topologyName, sendBudgetPerHour);
      // Nothing was sent, so this address should not sit in cooldown for it.
      addressCooldown.release(submitted);
      return uniformResponse();
    }

    try {
      final String magicLink = issueMagicLink(result.getPrincipalName());
      notificationProvider.send(new Notification(submitted, notificationSubject, magicLink,
          TimeUnit.MILLISECONDS.toSeconds(tokenTTL)));
    } catch (NotificationException e) {
      LOG.unableToDeliverNotification(e);
      // A transient relay failure should not lock the user out for the whole cooldown window
      // with no link to show for it. The token itself is left to expire on its own: it was
      // minted, and revoking it here would add a failure path for no security benefit.
      releaseAbuseControls(submitted);
    } catch (Exception e) {
      LOG.unableToIssueMagicLinkToken(e);
      releaseAbuseControls(submitted);
    }

    return uniformResponse();
  }

  private void releaseAbuseControls(final String email) {
    addressCooldown.release(email);
    sendBudget.release();
  }

  /**
   * Mint a one-time-use passcode token and build the link that carries it.
   *
   * <p>Only the MAC of the passcode is persisted, so the raw value exists solely inside the
   * returned link. There is no JWT here: a passcode token is just a token id plus a hashed
   * secret in the state service.
   *
   * @param principalName the identity the token authenticates as
   * @return the absolute magic link URL
   */
  private String issueMagicLink(final String principalName) throws UnsupportedEncodingException {
    final String tokenId = UUID.randomUUID().toString();
    final String passcode = UUID.randomUUID().toString();
    final long issueTime = System.currentTimeMillis();
    final long expiration = issueTime + tokenTTL;

    tokenStateService.addToken(tokenId, issueTime, expiration, tokenTTL);

    final TokenMetadata metadata = new TokenMetadata(principalName, "passwordless magic link");
    metadata.setPasscode(tokenMAC.hash(tokenId, issueTime, principalName, passcode));
    metadata.setOneTimeUse(true);
    tokenStateService.addMetadata(tokenId, metadata);

    LOG.issuedMagicLinkToken(topologyName, Tokens.getTokenIDDisplayText(tokenId));

    return buildMagicLink(MagicLinkTokens.encodePasscodeField(tokenId, passcode));
  }

  private String buildMagicLink(final String passcodeField) throws UnsupportedEncodingException {
    final StringBuilder link = new StringBuilder(linkBaseUrl);
    link.append(linkBaseUrl.indexOf('?') == -1 ? '?' : '&');
    link.append(URLEncoder.encode(linkQueryParam, StandardCharsets.UTF_8.name()))
        .append('=')
        .append(URLEncoder.encode(passcodeField, StandardCharsets.UTF_8.name()))
        .append("&originalUrl=")
        .append(URLEncoder.encode(landingPageUrl, StandardCharsets.UTF_8.name()));
    return link.toString();
  }

  private Response uniformResponse() {
    // 202: the request was accepted for processing. Deliberately not 200-with-detail or 404,
    // either of which would reveal whether an address is known.
    return Response.status(Response.Status.ACCEPTED)
        .entity(UNIFORM_RESPONSE)
        .type(MediaType.APPLICATION_JSON)
        .build();
  }

  /** Visible for testing. */
  void setValidatorService(final EmailDomainValidatorService validatorService) {
    this.validatorService = validatorService;
  }

  /** Visible for testing. */
  void setNotificationProvider(final NotificationProvider notificationProvider) {
    this.notificationProvider = notificationProvider;
  }

  /** Visible for testing. */
  void setAddressCooldown(final AddressCooldown addressCooldown) {
    this.addressCooldown = addressCooldown;
  }

  /** Visible for testing. */
  void setSendBudget(final SendBudget sendBudget) {
    this.sendBudget = sendBudget;
  }
}
