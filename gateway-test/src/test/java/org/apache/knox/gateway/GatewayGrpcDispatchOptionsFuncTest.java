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
import io.grpc.Status;
import org.apache.commons.lang3.StringUtils;
import org.apache.knox.test.TestUtils;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import static org.apache.knox.gateway.GrpcGatewayTestSupport.AUTHORIZATION_KEY;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.IDENTITY_KEY;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.anonymous;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.assertStatus;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.grpcService;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.unary;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.withHeaders;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Per-service dispatch params and the header rules (D7, D8). */
public class GatewayGrpcDispatchOptionsFuncTest {

  private static final int MAX_MESSAGE = 1024;
  /* Added by the gateway, as for HTTP dispatch, so the backend learns the client's address. */
  private static final String FORWARDED = "x-forwarded-context,x-forwarded-for,x-forwarded-host,"
      + "x-forwarded-port,x-forwarded-proto,x-forwarded-server,";

  private static GrpcGatewayTestSupport support;
  private static Channel gateway;

  @BeforeClass
  public static void setupSuite() throws Exception {
    support = new GrpcGatewayTestSupport("hdr.Echo", "fwd.Echo", "size.Echo");
    support.writeTopology("hdr", anonymous(), grpcService(support.backendUrl(), "hdr.Echo"));
    support.writeTopology("fwd", anonymous(), grpcService(support.backendUrl(), "fwd.Echo",
        "grpc.forward.authorization", "true"));
    support.writeTopology("size", anonymous(), grpcService(support.backendUrl(), "size.Echo",
        "grpc.max.inbound.message.size", Integer.toString(MAX_MESSAGE), "grpc.executor.threads", "2"));
    support.startGateway();
    gateway = support.channel(support.gatewayPort());
  }

  @AfterClass
  public static void cleanupSuite() throws Exception {
    if (support != null) {
      support.close();
    }
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testGatewayOnlyHeadersAreNotForwarded() {
    final Metadata headers = new Metadata();
    headers.put(key("cookie"), "session=secret");
    headers.put(key("x-knox-topology"), "hdr");
    headers.put(key("x-knox-grpc-call-id"), "spoofed");
    headers.put(AUTHORIZATION_KEY, "Bearer secret");
    headers.put(IDENTITY_KEY, "admin");
    headers.put(key("x-app-trace"), "t1");
    assertEquals("x-app-trace," + FORWARDED + "x-knox-effective-user", unary(withHeaders(gateway, headers), "hdr.Echo", "Headers", ""));
    assertTrue(unary(withHeaders(gateway, headers), "hdr.Echo", "x").contains("|user=anonymous|auth=false"));
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testAuthorizationForwardedWhenEnabled() {
    final Metadata headers = new Metadata();
    headers.put(AUTHORIZATION_KEY, "Bearer backend-token");
    assertEquals("authorization," + FORWARDED + "x-knox-effective-user", unary(withHeaders(gateway, headers), "fwd.Echo", "Headers", ""));
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testMaxInboundMessageSizeAppliesBothWays() {
    // Within the limit both ways.
    assertTrue(unary(gateway, "size.Echo", StringUtils.repeat('a', 100)).startsWith("size.Echo:"));
    // A request over the limit is refused by the gateway.
    assertStatus(Status.Code.RESOURCE_EXHAUSTED, () -> unary(gateway, "size.Echo", StringUtils.repeat('a', MAX_MESSAGE + 1)));
    // A request under the limit whose echoed response is over it is refused on the backend side.
    assertStatus(Status.Code.RESOURCE_EXHAUSTED, () -> unary(gateway, "size.Echo", StringUtils.repeat('a', MAX_MESSAGE - 10)));
  }

  private static Metadata.Key<String> key(String name) {
    return Metadata.Key.of(name, Metadata.ASCII_STRING_MARSHALLER);
  }
}
