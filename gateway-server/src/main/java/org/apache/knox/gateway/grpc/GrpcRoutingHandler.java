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

import org.apache.knox.gateway.GatewayMessages;
import org.apache.knox.gateway.filter.RequestPathRewriter;
import org.apache.knox.gateway.i18n.messages.MessagesFactory;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.BufferUtil;
import org.eclipse.jetty.util.Callback;

/**
 * Routes gRPC requests, whose path is always {@code /package.Service/Method}, to the topology that
 * serves the gRPC service by rewriting the path to
 * {@code /{gatewayPath}/{topology}{routePrefix}/package.Service/Method}. Runs before the topology
 * port mapping and default topology handling, which leave the rewritten path alone because it
 * already addresses a topology. Requests that are not gRPC, or that already address the gateway
 * path, pass through unchanged.
 */
public class GrpcRoutingHandler extends Handler.Wrapper {

  private static final GatewayMessages LOG = MessagesFactory.get(GatewayMessages.class);

  /* gRPC status codes, see https://grpc.github.io/grpc/core/md_doc_statuscodes.html */
  static final int GRPC_STATUS_FAILED_PRECONDITION = 9;
  static final int GRPC_STATUS_UNIMPLEMENTED = 12;

  private final GrpcRouteRegistry registry;
  private final String gatewayPath;
  private final String gatewayPathPrefix;

  public GrpcRoutingHandler(GrpcRouteRegistry registry, String gatewayPath) {
    this.registry = registry;
    this.gatewayPath = gatewayPath;
    this.gatewayPathPrefix = "/" + gatewayPath + "/";
  }

  @Override
  public boolean handle(Request request, Response response, Callback callback) throws Exception {
    final String contentType = request.getHeaders().get(HttpHeader.CONTENT_TYPE);
    final String path = request.getHttpURI().getPath();
    if (contentType == null || !contentType.startsWith(GrpcConstants.CONTENT_TYPE_GRPC)
        || path == null || path.startsWith(gatewayPathPrefix)) {
      return super.handle(request, response, callback);
    }

    final int methodSeparator = path.indexOf('/', 1);
    if (methodSeparator < 0) {
      return sendGrpcError(response, callback, GRPC_STATUS_UNIMPLEMENTED, "Not a gRPC method path");
    }
    final String serviceName = path.substring(1, methodSeparator);
    final int port = Request.getLocalPort(request);
    final GrpcRouteRegistry.Resolution resolution = registry.resolve(serviceName, port);

    switch (resolution.getOutcome()) {
      case FOUND:
        final GrpcRouteRegistry.Route route = resolution.getRoute();
        final String newPath = "/" + gatewayPath + "/" + route.getTopology() + route.getPrefix() + path;
        LOG.grpcRouteRewrite(path, newPath);
        final Request rewritten = RequestPathRewriter.rewritePath(request, newPath);
        rewritten.setAttribute(GrpcConstants.METHOD_ATTRIBUTE, path.substring(1));
        return super.handle(rewritten, response, callback);
      case AMBIGUOUS:
        // The candidate topologies are logged but not returned to an unauthenticated caller.
        LOG.grpcRouteAmbiguous(serviceName, resolution.getCandidates().toString());
        return sendGrpcError(response, callback, GRPC_STATUS_FAILED_PRECONDITION,
            "gRPC service " + serviceName + " is served by more than one topology; a topology qualifier is required");
      default:
        LOG.grpcRouteNotFound(serviceName, port);
        return sendGrpcError(response, callback, GRPC_STATUS_UNIMPLEMENTED,
            "gRPC service " + serviceName + " is not available");
    }
  }

  /* A "trailers-only" gRPC response: HTTP 200 with the gRPC status carried in the headers. */
  private static boolean sendGrpcError(Response response, Callback callback, int grpcStatus, String message) {
    response.setStatus(HttpStatus.OK_200);
    response.getHeaders().put(HttpHeader.CONTENT_TYPE, GrpcConstants.CONTENT_TYPE_GRPC);
    response.getHeaders().put("grpc-status", Integer.toString(grpcStatus));
    response.getHeaders().put("grpc-message", message);
    response.write(true, BufferUtil.EMPTY_BUFFER, callback);
    return true;
  }
}
