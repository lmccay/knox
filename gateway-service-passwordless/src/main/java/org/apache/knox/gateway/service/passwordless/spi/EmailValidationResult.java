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
 * The outcome of validating a submitted email address.
 *
 * <p>A result carries both a verdict and, when the address is accepted, the principal name
 * that the issued token should authenticate as. That name becomes the KnoxSSO subject and the
 * input to identity assertion and authorization, so a validator that maps email addresses into
 * an existing user namespace returns the mapped name here.
 *
 * <p>Instances are immutable.
 */
public final class EmailValidationResult {

  public enum Verdict {
    /** The address is valid for passwordless login; a magic link may be sent. */
    VALID,

    /** The address or its domain is not recognized. No link is sent. */
    UNKNOWN,

    /**
     * The address belongs to an organization that uses enterprise SSO. A magic link must not
     * be sent; the caller is expected to direct the user to their identity provider instead.
     */
    SSO_ENABLED
  }

  private final Verdict verdict;
  private final String principalName;

  private EmailValidationResult(final Verdict verdict, final String principalName) {
    this.verdict = verdict;
    this.principalName = principalName;
  }

  /**
   * Accept the address, authenticating as the given principal.
   *
   * @param principalName the resolved principal name; must not be null or blank
   * @return a VALID result
   */
  public static EmailValidationResult valid(final String principalName) {
    if (principalName == null || principalName.trim().isEmpty()) {
      throw new IllegalArgumentException("A valid result requires a principal name to authenticate as.");
    }
    return new EmailValidationResult(Verdict.VALID, principalName);
  }

  /** Reject the address as unrecognized. */
  public static EmailValidationResult unknown() {
    return new EmailValidationResult(Verdict.UNKNOWN, null);
  }

  /** Report that the address belongs to an SSO-enabled organization. */
  public static EmailValidationResult ssoEnabled() {
    return new EmailValidationResult(Verdict.SSO_ENABLED, null);
  }

  public Verdict getVerdict() {
    return verdict;
  }

  /**
   * @return the principal to authenticate as, or null unless the verdict is VALID
   */
  public String getPrincipalName() {
    return principalName;
  }

  public boolean isValid() {
    return Verdict.VALID == verdict;
  }

  public boolean isSsoEnabled() {
    return Verdict.SSO_ENABLED == verdict;
  }

  @Override
  public String toString() {
    // Deliberately omits the principal name: this is logged, and the submitted address is
    // personal data that should not land in logs as a side effect of diagnostics.
    return "EmailValidationResult{verdict=" + verdict + '}';
  }
}
