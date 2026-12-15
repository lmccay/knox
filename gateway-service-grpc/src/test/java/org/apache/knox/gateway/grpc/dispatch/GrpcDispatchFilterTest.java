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

import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.knox.gateway.grpc.GrpcConstants;
import org.easymock.EasyMock;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class GrpcDispatchFilterTest {

  @Test
  public void testMethodFromRoutingAttributeOrPathInfo() throws Exception {
    final GrpcDispatchFilter filter = init(params("grpc://localhost:1"));
    try {
      assertEquals("a.B/C", filter.resolveMethodName(request("a.B/C", "/svc/x.Y/Z")));
      assertEquals("x.Y/Z", filter.resolveMethodName(request(null, "/svc/x.Y/Z")));
      assertEquals("x.Y/Z", filter.resolveMethodName(request(null, "/x.Y/Z")));
    } finally {
      filter.destroy();
    }
  }

  @Test
  public void testNonGrpcRequestIsUnsupportedMediaType() throws Exception {
    final GrpcDispatchFilter filter = init(params("grpc://localhost:1"));
    try {
      final HttpServletRequest request = EasyMock.createNiceMock(HttpServletRequest.class);
      EasyMock.expect(request.getContentType()).andReturn("application/json").anyTimes();
      EasyMock.expect(request.getMethod()).andReturn("POST").anyTimes();
      final HttpServletResponse response = EasyMock.createMock(HttpServletResponse.class);
      response.sendError(HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE);
      EasyMock.replay(request, response);
      filter.doFilter(request, response, null);
      EasyMock.verify(response);
    } finally {
      filter.destroy();
    }
  }

  @Test
  public void testInvalidConfigurationFailsInit() throws Exception {
    assertInitFails(params(null), "No gRPC backend URL");
    assertInitFails(params("ftp://localhost:1"), "must be grpc[s]://");
    assertInitFails(params("grpc://localhost"), "must be grpc[s]://");
    final Map<String, String> badSize = params("grpc://localhost:1");
    badSize.put(GrpcChannelFactory.MAX_INBOUND_MESSAGE_SIZE_PARAM, "lots");
    assertInitFails(badSize, "Invalid value for grpc.max.inbound.message.size");
    final Map<String, String> badThreads = params("grpc://localhost:1");
    badThreads.put(GrpcDispatchFilter.EXECUTOR_THREADS_PARAM, "100000");
    assertInitFails(badThreads, "grpc.executor.threads is too large");
  }

  private static void assertInitFails(Map<String, String> params, String message) {
    try {
      init(params).destroy();
      fail("expected init to fail with " + message);
    } catch (ServletException e) {
      assertTrue(e.getMessage(), e.getMessage().contains(message));
    }
  }

  private static Map<String, String> params(String url) {
    final Map<String, String> params = new HashMap<>();
    params.put(GrpcConstants.BACKEND_URL_PARAM, url);
    params.put(GrpcConstants.ROUTE_PREFIX_PARAM, "/svc");
    return params;
  }

  private static GrpcDispatchFilter init(Map<String, String> params) throws ServletException {
    final ServletContext context = EasyMock.createNiceMock(ServletContext.class);
    final FilterConfig config = EasyMock.createNiceMock(FilterConfig.class);
    EasyMock.expect(config.getServletContext()).andReturn(context).anyTimes();
    EasyMock.expect(config.getInitParameter(EasyMock.anyString()))
        .andAnswer(() -> params.get((String) EasyMock.getCurrentArguments()[0])).anyTimes();
    EasyMock.replay(context, config);
    final GrpcDispatchFilter filter = new GrpcDispatchFilter();
    filter.init(config);
    return filter;
  }

  private static HttpServletRequest request(String methodAttribute, String pathInfo) {
    final HttpServletRequest request = EasyMock.createNiceMock(HttpServletRequest.class);
    EasyMock.expect(request.getAttribute(GrpcConstants.METHOD_ATTRIBUTE)).andReturn(methodAttribute).anyTimes();
    EasyMock.expect(request.getPathInfo()).andReturn(pathInfo).anyTimes();
    EasyMock.replay(request);
    return request;
  }
}
