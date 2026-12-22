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

/**
 * Decides whether a submitted email address may be used for passwordless login, and resolves
 * it to the principal name the issued token should authenticate as.
 *
 * <p>Implementations are discovered with {@link java.util.ServiceLoader} and selected by
 * {@link #getName()} from the {@code passwordless.domain.validators} topology parameter. When
 * several are configured they are applied in the configured order, and every one must accept
 * the address -- the same AND-combination the pre-auth provider uses for its validator chain.
 *
 * <p>This is the hook for checking an address against a directory, looking up whether the
 * owning organization has enabled enterprise SSO, or mapping an address into an existing user
 * namespace.
 *
 * <p>Implementations must be thread-safe: a single instance serves concurrent requests.
 */
public interface EmailDomainValidator {

  /**
   * Prepare this validator. Called once, before any call to {@link #validate(String)}.
   *
   * @param config the topology service parameters, with the {@code passwordless.} prefix intact
   * @throws Exception if the validator cannot be configured, which fails the deployment
   */
  default void init(Map<String, String> config) throws Exception {
    // no-op by default
  }

  /** Release any resources held by this validator. */
  default void destroy() {
    // no-op by default
  }

  /**
   * Validate a submitted email address.
   *
   * <p>Implementations should not throw for an address that is merely invalid -- return
   * {@link EmailValidationResult#unknown()} instead. An exception is for a validator that
   * cannot reach its backing store, and is treated as a failure to validate.
   *
   * @param email the submitted address, already trimmed but otherwise unmodified
   * @return the verdict, never null
   */
  EmailValidationResult validate(String email);

  /**
   * The name this validator is selected by in configuration. Defaults to the implementing
   * class name.
   */
  default String getName() {
    return getClass().getName();
  }
}
