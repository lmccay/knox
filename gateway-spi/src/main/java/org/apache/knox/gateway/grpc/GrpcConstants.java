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
package org.apache.knox.gateway.grpc;

/**
 * Names shared between the gateway server (deployment and routing) and the gRPC
 * dispatch implementation.
 */
public final class GrpcConstants {

  /** Name of the dispatch contributor that proxies gRPC; used as {@code <dispatch contributor-name="grpc"/>}. */
  public static final String DISPATCH_CONTRIBUTOR_NAME = "grpc";

  /**
   * Comma-separated fully qualified gRPC service names served by a Knox service. Declared as a
   * dispatch param in the service definition and optionally replaced by a topology service param.
   */
  public static final String SERVICES_PARAM = "grpc.services";

  /** Filter param carrying the Knox route prefix of the service, e.g. {@code /grpctest}. */
  public static final String ROUTE_PREFIX_PARAM = "grpc.route.prefix";

  /** Filter param carrying the backend URL of the service. */
  public static final String BACKEND_URL_PARAM = "grpc.backend.url";

  /**
   * Request attribute set by the routing handler to the original gRPC method path
   * ({@code package.Service/Method}, without a leading slash).
   */
  public static final String METHOD_ATTRIBUTE = "knox.grpc.method";

  /** Name of the per-topology route table written into the topology web app's WEB-INF. */
  public static final String ROUTES_FILE_NAME = "grpc-routes.properties";

  /** Content type prefix of gRPC requests. */
  public static final String CONTENT_TYPE_GRPC = "application/grpc";

  private GrpcConstants() {
  }
}
