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

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;

import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Applies the gateway's header policy to a gRPC request at the point where the servlet adapter
 * turns its headers into gRPC metadata for the backend call:
 * <ul>
 *   <li>removes connection-level and transport-owned headers, and headers configured not to
 *       reach the backend (client credentials, any client-supplied identity header);</li>
 *   <li>adds the identity asserted by the provider chain;</li>
 *   <li>reports every header name in lower case. The adapter copies header names into metadata
 *       verbatim and HTTP/2 requires lower-case names, but headers added by wrappers earlier in the
 *       provider chain (for example {@code X-Forwarded-For}) are mixed case.</li>
 * </ul>
 * Only header methods are overridden. The adapter reads the body and writes the response with
 * non-blocking I/O through this wrapper, so the stream methods must stay those of the wrapped
 * request.
 */
class GrpcIdentityRequestWrapper extends HttpServletRequestWrapper {

  /* Connection-level or transport-owned headers that must never become backend metadata. */
  static final Set<String> NON_FORWARDED_HEADERS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
      "host", "connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade",
      "te", "content-length", "content-type", "user-agent")));

  private final String identityHeader;
  private final String identity;
  private final Set<String> removed;

  /**
   * @param request the request from the provider chain
   * @param identityHeader lower-case name of the header carrying the asserted identity
   * @param identity the asserted identity, or null if there is none
   * @param removedHeaders lower-case names of additional headers to remove
   */
  GrpcIdentityRequestWrapper(HttpServletRequest request, String identityHeader, String identity,
                             Set<String> removedHeaders) {
    super(request);
    this.identityHeader = identityHeader;
    this.identity = identity;
    this.removed = removedHeaders;
  }

  private boolean isRemoved(String lowerCaseName) {
    return NON_FORWARDED_HEADERS.contains(lowerCaseName) || removed.contains(lowerCaseName)
        || lowerCaseName.equals(identityHeader);
  }

  @Override
  public String getHeader(String name) {
    final String lower = name.toLowerCase(Locale.ROOT);
    if (lower.equals(identityHeader)) {
      return identity;
    }
    return isRemoved(lower) ? null : super.getHeader(name);
  }

  @Override
  public Enumeration<String> getHeaders(String name) {
    final String lower = name.toLowerCase(Locale.ROOT);
    if (lower.equals(identityHeader)) {
      return identity == null ? Collections.emptyEnumeration() : Collections.enumeration(Collections.singletonList(identity));
    }
    return isRemoved(lower) ? Collections.emptyEnumeration() : super.getHeaders(name);
  }

  @Override
  public Enumeration<String> getHeaderNames() {
    final Set<String> names = new LinkedHashSet<>();
    final Enumeration<String> original = super.getHeaderNames();
    while (original != null && original.hasMoreElements()) {
      final String lower = original.nextElement().toLowerCase(Locale.ROOT);
      if (!isRemoved(lower)) {
        names.add(lower);
      }
    }
    if (identity != null) {
      names.add(identityHeader);
    }
    return Collections.enumeration(names);
  }
}
