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
package org.apache.knox.gateway.filter;

import org.eclipse.jetty.http.HttpURI;
import org.eclipse.jetty.server.Request;

/**
 * Rewrites the path of a Jetty core request before it reaches the topology contexts. Shared by
 * the handlers that map requests onto {@code /{gatewayPath}/{topology}/...} (topology port
 * mapping, the default topology, and gRPC routing).
 */
public final class RequestPathRewriter {

  private RequestPathRewriter() {
  }

  /**
   * Wraps the given request so that its {@link HttpURI} reports the supplied
   * path instead of the original one. All other URI components (scheme,
   * authority, query, fragment) are preserved.
   *
   * @param request the request to wrap
   * @param newPath the path the wrapped request reports
   * @return the wrapped request
   */
  public static Request rewritePath(final Request request, final String newPath) {
    final HttpURI original = request.getHttpURI();
    final HttpURI rewritten = HttpURI.build(original).path(newPath).asImmutable();

    return new Request.Wrapper(request) {
      @Override
      public HttpURI getHttpURI() {
        return rewritten;
      }
    };
  }
}
