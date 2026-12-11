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
package org.apache.knox.gateway.deploy;

import org.apache.knox.gateway.deploy.impl.ServiceDefinitionDeploymentContributor;
import org.apache.knox.gateway.grpc.GrpcConstants;
import org.apache.knox.gateway.service.definition.CustomDispatch;
import org.apache.knox.gateway.service.definition.Route;
import org.apache.knox.gateway.service.definition.ServiceDefinition;
import org.apache.knox.gateway.topology.Service;
import org.apache.knox.gateway.topology.Topology;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Resolves the gRPC routes of a topology at deployment time: which topology services use the
 * {@code grpc} dispatch, which fully qualified gRPC service names each one serves, and the Knox
 * route prefix those names map to.
 */
public final class GrpcDeploymentSupport {

  private static final Pattern SERVICE_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_.]*");
  private static final String ROUTE_SUFFIX = "/**";

  private GrpcDeploymentSupport() {
  }

  /**
   * @param topology the topology being deployed
   * @return true if any service in the topology uses the gRPC dispatch
   */
  public static boolean hasGrpcServices(Topology topology) {
    for (Service service : topology.getServices()) {
      if (getGrpcDefinition(service) != null) {
        return true;
      }
    }
    return false;
  }

  /**
   * @param topology the topology being deployed
   * @return gRPC service name to Knox route prefix (e.g. {@code /grpctest}), in declaration order
   * @throws DeploymentException if a gRPC service is misconfigured or two services claim the same name
   */
  public static Map<String, String> resolveRoutes(Topology topology) {
    final Map<String, String> routes = new LinkedHashMap<>();
    for (Service service : topology.getServices()) {
      final ServiceDefinition definition = getGrpcDefinition(service);
      if (definition == null) {
        continue;
      }
      final String prefix = getRoutePrefix(definition);
      for (String name : getServiceNames(service, definition)) {
        if (!SERVICE_NAME.matcher(name).matches() || name.indexOf('.') < 0) {
          throw new DeploymentException("Invalid gRPC service name '" + name + "' for service "
              + service.getRole() + " in topology " + topology.getName()
              + "; names must be fully qualified, e.g. package.Service");
        }
        final String existing = routes.putIfAbsent(name, prefix);
        if (existing != null) {
          throw new DeploymentException("gRPC service name '" + name + "' is claimed by more than one service"
              + " in topology " + topology.getName());
        }
      }
    }
    return routes;
  }

  private static ServiceDefinition getGrpcDefinition(Service service) {
    final ServiceDeploymentContributor contributor =
        DeploymentFactory.getServiceContributor(service.getRole(), service.getName(), service.getVersion());
    if (!(contributor instanceof ServiceDefinitionDeploymentContributor)) {
      return null;
    }
    final ServiceDefinition definition = ((ServiceDefinitionDeploymentContributor) contributor).getServiceDefinition();
    final CustomDispatch dispatch = getEffectiveDispatch(service, definition);
    if (dispatch != null && GrpcConstants.DISPATCH_CONTRIBUTOR_NAME.equals(dispatch.getContributorName())) {
      return definition;
    }
    return null;
  }

  /* Same precedence as ServiceDefinitionDeploymentContributor: topology, then route, then definition. */
  private static CustomDispatch getEffectiveDispatch(Service service, ServiceDefinition definition) {
    if (service.getDispatch() != null) {
      return service.getDispatch();
    }
    final List<Route> routes = definition.getRoutes();
    if (routes != null && routes.size() == 1 && routes.get(0).getDispatch() != null) {
      return routes.get(0).getDispatch();
    }
    return definition.getDispatch();
  }

  private static String getRoutePrefix(ServiceDefinition definition) {
    final List<Route> routes = definition.getRoutes();
    if (routes == null || routes.size() != 1) {
      throw new DeploymentException("gRPC service definition " + definition.getRole()
          + " must declare exactly one route");
    }
    final String path = routes.get(0).getPath();
    if (path == null || !path.startsWith("/") || !path.endsWith(ROUTE_SUFFIX)
        || path.length() <= ROUTE_SUFFIX.length() + 1) {
      throw new DeploymentException("gRPC service definition " + definition.getRole()
          + " must declare a route of the form /<prefix>/**, found: " + path);
    }
    return path.substring(0, path.length() - ROUTE_SUFFIX.length());
  }

  private static String[] getServiceNames(Service service, ServiceDefinition definition) {
    String names = service.getParams().get(GrpcConstants.SERVICES_PARAM);
    if (names == null) {
      final CustomDispatch dispatch = getEffectiveDispatch(service, definition);
      names = dispatch.getParams().get(GrpcConstants.SERVICES_PARAM);
    }
    if (names == null || names.trim().isEmpty()) {
      throw new DeploymentException("gRPC service " + service.getRole() + " declares no "
          + GrpcConstants.SERVICES_PARAM + " in its service definition or topology");
    }
    return names.trim().split("\\s*,\\s*");
  }
}
