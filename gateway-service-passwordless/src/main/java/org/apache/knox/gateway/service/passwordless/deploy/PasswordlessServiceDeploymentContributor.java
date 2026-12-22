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
package org.apache.knox.gateway.service.passwordless.deploy;

import org.apache.knox.gateway.jersey.JerseyServiceDeploymentContributorBase;

/**
 * Contributes the passwordless service to a topology under the {@code PASSWORDLESS} role.
 *
 * <p>The base class wires the standard provider chain in front of these resources, including
 * the federation provider. The initiate endpoint therefore has to be listed in the federation
 * provider's unauthenticated path list -- an unauthenticated caller is the whole point of it.
 */
public class PasswordlessServiceDeploymentContributor extends JerseyServiceDeploymentContributorBase {

  @Override
  public String getRole() {
    return "PASSWORDLESS";
  }

  @Override
  public String getName() {
    return "PasswordlessService";
  }

  @Override
  protected String[] getPackages() {
    return new String[] {"org.apache.knox.gateway.service.passwordless"};
  }

  /**
   * Must stay consistent with the {@code passwordless/} prefix in
   * {@link org.apache.knox.gateway.service.passwordless.PasswordlessConstants#BASE_RESOURCE_PATH}.
   * The prefix is required because this service is deployed alongside KNOXSSO, whose own
   * resources are served from {@code api/**}.
   */
  @Override
  protected String[] getPatterns() {
    return new String[] {"passwordless/api/**?**"};
  }
}
