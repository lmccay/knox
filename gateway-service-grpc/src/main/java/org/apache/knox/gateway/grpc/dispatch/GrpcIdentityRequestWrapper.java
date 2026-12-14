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
import java.util.Map;
import java.util.Set;

/**
 * Applies the header policy to a gRPC request before the servlet adapter turns its headers into
 * call metadata. Removes connection-level headers and the configured headers, and replaces any
 * client-supplied copy of an added header (identity, internal call id) with the gateway's value.
 *
 * <p>Only header methods are overridden: the request streams must reach the adapter untouched for
 * non-blocking I/O to work.</p>
 */
class GrpcIdentityRequestWrapper extends HttpServletRequestWrapper {

  /* Connection-level or transport-owned headers that must never become backend metadata. */
  static final Set<String> NON_FORWARDED_HEADERS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
      "host", "connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade",
      "te", "content-length", "content-type", "user-agent")));

  private final Map<String, String> added;
  private final Set<String> removed;

  /**
   * @param request the request from the provider chain
   * @param addedHeaders lower-case header names and the values the gateway sets for them; a null
   *                     value removes the header without adding one
   * @param removedHeaders lower-case names of additional headers to remove
   */
  GrpcIdentityRequestWrapper(HttpServletRequest request, Map<String, String> addedHeaders,
                             Set<String> removedHeaders) {
    super(request);
    this.added = addedHeaders;
    this.removed = removedHeaders;
  }

  private boolean isRemoved(String lowerCaseName) {
    return NON_FORWARDED_HEADERS.contains(lowerCaseName) || removed.contains(lowerCaseName);
  }

  @Override
  public String getHeader(String name) {
    final String lower = name.toLowerCase(Locale.ROOT);
    if (added.containsKey(lower)) {
      return added.get(lower);
    }
    return isRemoved(lower) ? null : super.getHeader(name);
  }

  @Override
  public Enumeration<String> getHeaders(String name) {
    final String lower = name.toLowerCase(Locale.ROOT);
    if (added.containsKey(lower)) {
      final String value = added.get(lower);
      return value == null ? Collections.emptyEnumeration() : Collections.enumeration(Collections.singletonList(value));
    }
    return isRemoved(lower) ? Collections.emptyEnumeration() : super.getHeaders(name);
  }

  @Override
  public Enumeration<String> getHeaderNames() {
    final Set<String> names = new LinkedHashSet<>();
    final Enumeration<String> original = super.getHeaderNames();
    while (original != null && original.hasMoreElements()) {
      final String lower = original.nextElement().toLowerCase(Locale.ROOT);
      if (!isRemoved(lower) && !added.containsKey(lower)) {
        names.add(lower);
      }
    }
    added.forEach((name, value) -> {
      if (value != null) {
        names.add(name);
      }
    });
    return Collections.enumeration(names);
  }
}
