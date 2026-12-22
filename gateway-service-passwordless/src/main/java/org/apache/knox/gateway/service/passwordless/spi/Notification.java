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

/**
 * A message to be delivered to a user, carrying a single-use login link.
 *
 * <p>Instances are immutable. The {@code magicLink} is a bearer credential: it must not be
 * logged, echoed in a response, or retained after delivery.
 */
public final class Notification {

  private final String recipient;
  private final String subject;
  private final String magicLink;
  private final long expiresInSeconds;

  /**
   * @param recipient        the destination address
   * @param subject          the message subject line
   * @param magicLink        the single-use login URL
   * @param expiresInSeconds how long the link remains valid, for inclusion in the message body
   */
  public Notification(final String recipient, final String subject, final String magicLink,
                      final long expiresInSeconds) {
    this.recipient = recipient;
    this.subject = subject;
    this.magicLink = magicLink;
    this.expiresInSeconds = expiresInSeconds;
  }

  public String getRecipient() {
    return recipient;
  }

  public String getSubject() {
    return subject;
  }

  /**
   * @return the single-use login URL. Treat as a credential: do not log it.
   */
  public String getMagicLink() {
    return magicLink;
  }

  public long getExpiresInSeconds() {
    return expiresInSeconds;
  }

  @Override
  public String toString() {
    // Deliberately omits both the recipient and the link. This type is easy to reach for when
    // adding a log statement, and either field would leak (personal data, or a live credential).
    return "Notification{subject=" + subject + ", expiresInSeconds=" + expiresInSeconds + '}';
  }
}
