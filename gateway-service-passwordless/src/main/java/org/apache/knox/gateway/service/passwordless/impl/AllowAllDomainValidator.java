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

import org.apache.knox.gateway.service.passwordless.spi.EmailDomainValidator;
import org.apache.knox.gateway.service.passwordless.spi.EmailValidationResult;

/**
 * Accepts any syntactically well-formed address, authenticating as the address itself.
 *
 * <p>This performs no domain or directory check, so any address that parses can obtain a
 * session. It exists for development and for deployments that front this service with their
 * own access control; a production deployment should configure
 * {@link ConfiguredDomainValidator} or a validator backed by its own directory.
 */
public class AllowAllDomainValidator implements EmailDomainValidator {

  public static final String NAME = "AllowAll";

  @Override
  public EmailValidationResult validate(final String email) {
    return EmailAddresses.isWellFormed(email)
        ? EmailValidationResult.valid(email)
        : EmailValidationResult.unknown();
  }

  @Override
  public String getName() {
    return NAME;
  }
}
