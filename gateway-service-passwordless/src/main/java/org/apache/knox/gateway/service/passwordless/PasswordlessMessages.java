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

import org.apache.knox.gateway.i18n.messages.Message;
import org.apache.knox.gateway.i18n.messages.MessageLevel;
import org.apache.knox.gateway.i18n.messages.Messages;
import org.apache.knox.gateway.i18n.messages.StackTrace;

/**
 * Log messages for the passwordless service.
 *
 * <p>No message takes an email address or a magic link. Both are sensitive -- one is personal
 * data, the other a live credential -- and a log line is the easiest place to leak either.
 * Tokens are identified by their masked id instead.
 */
@Messages(logger = "org.apache.knox.gateway.service.passwordless")
public interface PasswordlessMessages {

  @Message(level = MessageLevel.INFO, text = "Passwordless service ({0}) issued magic link token {1}")
  void issuedMagicLinkToken(String topologyName, String tokenId);

  @Message(level = MessageLevel.INFO,
      text = "Passwordless service ({0}) rejected a login request: the address was not recognized")
  void addressNotRecognized(String topologyName);

  @Message(level = MessageLevel.INFO,
      text = "Passwordless service ({0}) declined to send a magic link: the organization uses enterprise SSO")
  void ssoEnabledOrganization(String topologyName);

  @Message(level = MessageLevel.WARN, text = "A login request was submitted with no email address.")
  void missingEmailAddress();

  @Message(level = MessageLevel.ERROR, text = "Unable to issue a magic link token.")
  void unableToIssueMagicLinkToken(@StackTrace(level = MessageLevel.DEBUG) Exception e);

  @Message(level = MessageLevel.ERROR, text = "Unable to deliver the magic link notification.")
  void unableToDeliverNotification(@StackTrace(level = MessageLevel.DEBUG) Exception e);

  @Message(level = MessageLevel.WARN,
      text = "The configured magic link TTL is invalid: {0} - using the default instead.")
  void invalidTokenTTL(String ttl);

  @Message(level = MessageLevel.INFO, text = "Selected notification provider: {0}")
  void selectedNotificationProvider(String providerName);

  @Message(level = MessageLevel.WARN,
      text = "No notification provider is configured. Magic links will be written to the log only "
          + "and no mail will be sent. Do not use this configuration in production.")
  void noNotificationProviderConfigured();

  @Message(level = MessageLevel.INFO, text = "Using email domain validators: {0}")
  void selectedDomainValidators(String validatorNames);

  @Message(level = MessageLevel.ERROR, text = "Email domain validator {0} failed to validate an address.")
  void domainValidatorFailed(String validatorName, @StackTrace(level = MessageLevel.DEBUG) Exception e);

  @Message(level = MessageLevel.WARN,
      text = "A magic link was generated but no notification provider could deliver it. "
          + "Link for token {0} (expires in {1}s): {2}")
  void magicLinkNotDelivered(String tokenId, long expiresInSeconds, String magicLink);

  @Message(level = MessageLevel.INFO,
      text = "Passwordless service ({0}) suppressed a duplicate request: the address already has "
          + "an unexpired link.")
  void addressInCooldown(String topologyName);

  /**
   * Exhaustion means either an attack in progress or a budget set below real demand. Logged at
   * ERROR so it is alarmable -- while exhausted, nobody can sign in passwordlessly.
   */
  @Message(level = MessageLevel.ERROR,
      text = "Passwordless service ({0}) has exhausted its hourly send budget of {1}. No further "
          + "magic links will be sent until the budget refills. This is either an abuse attempt "
          + "or a budget set too low; see " + PasswordlessConstants.SEND_BUDGET_PER_HOUR + '.')
  void sendBudgetExhausted(String topologyName, int budgetPerHour);

  @Message(level = MessageLevel.INFO,
      text = "Passwordless service ({0}) send budget: {1} per hour, burst {2}.")
  void sendBudgetConfigured(String topologyName, int budgetPerHour, int burst);

  @Message(level = MessageLevel.WARN,
      text = "Passwordless service ({0}) is configured with no send budget cap. An abusive caller "
          + "can use this endpoint to send unlimited mail. Set "
          + PasswordlessConstants.SEND_BUDGET_PER_HOUR + " unless an external control caps it.")
  void sendBudgetUnlimited(String topologyName);

  @Message(level = MessageLevel.WARN,
      text = "The configured send budget is invalid: {0} - using the default instead.")
  void invalidSendBudget(String budget);

  @Message(level = MessageLevel.WARN,
      text = "The configured send budget burst is invalid: {0} - using the hourly rate instead.")
  void invalidSendBudgetBurst(String burst);

  @Message(level = MessageLevel.WARN,
      text = "The configured address cooldown is invalid: {0} - using the link TTL instead.")
  void invalidAddressCooldown(String cooldown);
}
