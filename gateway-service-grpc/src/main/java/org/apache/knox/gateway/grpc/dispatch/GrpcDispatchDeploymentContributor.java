/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.knox.gateway.grpc.dispatch;

import org.apache.knox.gateway.deploy.DeploymentContext;
import org.apache.knox.gateway.deploy.ProviderDeploymentContributorBase;
import org.apache.knox.gateway.descriptor.FilterDescriptor;
import org.apache.knox.gateway.descriptor.FilterParamDescriptor;
import org.apache.knox.gateway.descriptor.ResourceDescriptor;
import org.apache.knox.gateway.grpc.GrpcConstants;
import org.apache.knox.gateway.topology.Provider;
import org.apache.knox.gateway.topology.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Contributes {@link GrpcDispatchFilter} as the dispatch of services whose definition declares
 * {@code <dispatch contributor-name="grpc"/>}.
 */
public class GrpcDispatchDeploymentContributor extends ProviderDeploymentContributorBase {

  private static final String ROLE = "dispatch";
  private static final String ROUTE_SUFFIX = "/**";

  @Override
  public String getRole() {
    return ROLE;
  }

  @Override
  public String getName() {
    return GrpcConstants.DISPATCH_CONTRIBUTOR_NAME;
  }

  @Override
  public void contributeFilter(DeploymentContext context, Provider provider, Service service,
                               ResourceDescriptor resource, List<FilterParamDescriptor> params) {
    // Dispatch params from the service definition, then topology service params, which win.
    final Map<String, String> filterParams = new LinkedHashMap<>();
    if (params != null) {
      for (FilterParamDescriptor param : params) {
        filterParams.put(param.name(), param.value());
      }
    }
    filterParams.putAll(service.getParams());
    filterParams.put(GrpcConstants.BACKEND_URL_PARAM, service.getUrl());
    filterParams.put(GrpcConstants.ROUTE_PREFIX_PARAM, getRoutePrefix(resource.pattern()));

    final FilterDescriptor filter = resource.addFilter()
        .name(getName()).role(getRole()).impl(GrpcDispatchFilter.class);
    filterParams.forEach((name, value) -> {
      if (value != null) {
        filter.param().name(name).value(value);
      }
    });
  }

  private static String getRoutePrefix(String pattern) {
    if (pattern != null && pattern.endsWith(ROUTE_SUFFIX)) {
      return pattern.substring(0, pattern.length() - ROUTE_SUFFIX.length());
    }
    return pattern;
  }
}
