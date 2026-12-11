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
package org.apache.knox.gateway;

import io.grpc.Channel;
import io.grpc.Metadata;
import org.apache.knox.test.TestUtils;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.apache.knox.gateway.GrpcGatewayTestSupport.BACKEND_COOKIE;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.SET_COOKIE_KEY;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.acls;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.assertFullDuplexBidi;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.basic;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.capturingResponseHeaders;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.grpcService;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.shiro;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.unary;
import static org.junit.Assert.assertEquals;

/**
 * KNOX-3402 matrix M7: M4 (Shiro + AclsAuthz) with cookie scoping to path enabled, so
 * {@code CookieScopeServletFilter} wraps the gRPC response in {@code CookieScopeResponseWrapper}.
 * The backend sends a {@code set-cookie} response header on every call. Streaming is unaffected;
 * the cookie is currently not scoped (see {@link #testM7UnaryWithCookieScoping}).
 */
public class GatewayGrpcCookieScopingFuncTest {

  private static GrpcGatewayTestSupport support;
  private static Channel hdfs;

  @BeforeClass
  public static void setupSuite() throws Exception {
    support = new GrpcGatewayTestSupport("m7.Echo");
    support.getConfig().setCookieScopingToPathEnabled(true);
    support.writeTopology("m7", shiro(support.ldapUrl()) + acls("hdfs;*;*"), grpcService(support.backendUrl(), "m7.Echo"));
    support.startGateway();
    hdfs = basic(support.channel(support.gatewayPort()), "hdfs", "hdfs-password");
  }

  @AfterClass
  public static void cleanupSuite() throws Exception {
    if (support != null) {
      support.close();
    }
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM7UnaryWithCookieScoping() {
    final AtomicReference<Metadata> headers = new AtomicReference<>();
    assertEquals("m7.Echo:hello|user=hdfs|auth=false",
        unary(capturingResponseHeaders(hdfs, headers), "m7.Echo", "hello"));
    // Baseline, not desired behavior: grpc-servlet adds response headers with lowercase names
    // (set-cookie) and CookieScopeResponseWrapper matches "Set-Cookie" case-sensitively, so the
    // cookie passes through unscoped. The same applies to any lowercase Set-Cookie from a backend.
    assertEquals(BACKEND_COOKIE, headers.get().get(SET_COOKIE_KEY));
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM7BidiIsFullDuplexWithCookieScoping() throws Exception {
    assertFullDuplexBidi(hdfs, "m7.Echo");
  }
}
