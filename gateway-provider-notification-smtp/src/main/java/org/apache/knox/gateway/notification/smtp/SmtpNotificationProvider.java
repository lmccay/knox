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

import java.util.Map;
import java.util.Properties;

import jakarta.mail.Authenticator;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;

import org.apache.commons.lang3.StringUtils;
import org.apache.knox.gateway.service.passwordless.spi.Notification;
import org.apache.knox.gateway.service.passwordless.spi.NotificationException;
import org.apache.knox.gateway.service.passwordless.spi.NotificationProvider;
import org.apache.knox.gateway.services.security.AliasService;

/**
 * Delivers magic links over SMTP.
 *
 * <p>Selected when {@code passwordless.smtp.host} is configured. The credential, if any, is
 * read from the gateway credential store through an alias -- there is deliberately no
 * plaintext password parameter.
 *
 * <p>Connect and read timeouts are always set. Jakarta Mail defaults both to infinite, which on
 * an unreachable relay would pin the request thread serving an unauthenticated endpoint.
 */
public class SmtpNotificationProvider implements NotificationProvider {

  public static final String NAME = "SMTP";

  private static final String PREFIX = "passwordless.smtp.";

  public static final String HOST = PREFIX + "host";
  public static final String PORT = PREFIX + "port";
  public static final String FROM = PREFIX + "from";
  public static final String USERNAME = PREFIX + "username";
  /** Alias of the SMTP password in the gateway credential store. */
  public static final String PASSWORD_ALIAS = PREFIX + "password.alias";
  public static final String STARTTLS = PREFIX + "starttls";
  public static final String SSL = PREFIX + "ssl";
  public static final String CONNECTION_TIMEOUT = PREFIX + "connectiontimeout";
  public static final String TIMEOUT = PREFIX + "timeout";

  static final String DEFAULT_PORT = "587";
  static final String DEFAULT_CONNECTION_TIMEOUT = "10000";
  static final String DEFAULT_TIMEOUT = "10000";

  private String from;
  private Session session;

  @Override
  public boolean supportsConfig(final Map<String, String> config) {
    return config != null && StringUtils.isNotBlank(config.get(HOST));
  }

  @Override
  public void init(final Map<String, String> config, final AliasService aliasService) throws Exception {
    final String host = config.get(HOST);
    if (StringUtils.isBlank(host)) {
      throw new IllegalStateException(HOST + " is required by the SMTP notification provider.");
    }

    from = config.get(FROM);
    if (StringUtils.isBlank(from)) {
      // Without a sender the relay would either reject the message or substitute something
      // arbitrary, so require it rather than guessing.
      throw new IllegalStateException(FROM + " is required by the SMTP notification provider.");
    }

    final String port = config.getOrDefault(PORT, DEFAULT_PORT);
    final boolean useSsl = Boolean.parseBoolean(config.get(SSL));
    // STARTTLS defaults on: this connection carries a live login credential, so plaintext
    // delivery has to be an explicit opt-out rather than the default.
    final boolean startTls = !"false".equalsIgnoreCase(config.get(STARTTLS));

    final Properties props = new Properties();
    props.setProperty("mail.smtp.host", host);
    props.setProperty("mail.smtp.port", port);
    props.setProperty("mail.smtp.connectiontimeout",
        config.getOrDefault(CONNECTION_TIMEOUT, DEFAULT_CONNECTION_TIMEOUT));
    props.setProperty("mail.smtp.timeout", config.getOrDefault(TIMEOUT, DEFAULT_TIMEOUT));
    props.setProperty("mail.smtp.writetimeout", config.getOrDefault(TIMEOUT, DEFAULT_TIMEOUT));
    props.setProperty("mail.smtp.starttls.enable", String.valueOf(startTls));
    if (useSsl) {
      props.setProperty("mail.smtp.ssl.enable", "true");
    }
    // Verify the relay's certificate against the default trust store. Jakarta Mail will
    // otherwise accept any certificate, which would make STARTTLS trivially interceptable.
    props.setProperty("mail.smtp.ssl.checkserveridentity", "true");

    final String username = config.get(USERNAME);
    final String passwordAlias = config.get(PASSWORD_ALIAS);

    if (StringUtils.isNotBlank(username)) {
      if (StringUtils.isBlank(passwordAlias)) {
        throw new IllegalStateException(PASSWORD_ALIAS + " is required when " + USERNAME + " is set.");
      }
      if (aliasService == null) {
        throw new IllegalStateException("The alias service is required to resolve " + PASSWORD_ALIAS + '.');
      }
      final char[] password = aliasService.getPasswordFromAliasForGateway(passwordAlias);
      if (password == null) {
        throw new IllegalStateException("No credential found for alias " + passwordAlias
            + ". Add it with 'knoxcli create-alias'.");
      }
      props.setProperty("mail.smtp.auth", "true");
      final String secret = new String(password);
      session = Session.getInstance(props, new Authenticator() {
        @Override
        protected PasswordAuthentication getPasswordAuthentication() {
          return new PasswordAuthentication(username, secret);
        }
      });
    } else {
      session = Session.getInstance(props);
    }
  }

  @Override
  public void send(final Notification notification) throws NotificationException {
    try {
      final MimeMessage message = new MimeMessage(session);
      message.setFrom(new InternetAddress(from));
      // strict parsing, so a malformed recipient is rejected rather than silently rewritten
      message.setRecipients(Message.RecipientType.TO,
          InternetAddress.parse(notification.getRecipient(), true));
      message.setSubject(notification.getSubject(), "UTF-8");
      message.setText(buildBody(notification), "UTF-8");
      Transport.send(message);
    } catch (MessagingException e) {
      // The cause is attached but the message deliberately names neither the recipient nor the
      // link, since this is logged.
      throw new NotificationException("Unable to send the magic link over SMTP.", e);
    }
  }

  static String buildBody(final Notification notification) {
    final long minutes = Math.max(1, notification.getExpiresInSeconds() / 60);
    return "Use the link below to sign in:\n\n"
        + notification.getMagicLink() + "\n\n"
        + "This link can be used once and expires in about " + minutes + " minute(s).\n"
        + "If you did not request it, you can ignore this message.\n";
  }

  @Override
  public String getName() {
    return NAME;
  }

  /** Visible for testing: the configured sender address. */
  String getFrom() {
    return from;
  }

  /** Visible for testing: the session properties actually applied. */
  Properties getSessionProperties() {
    return session == null ? new Properties() : session.getProperties();
  }
}
