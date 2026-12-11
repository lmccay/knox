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
import io.grpc.Status;
import org.apache.knox.test.TestUtils;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import static org.apache.knox.gateway.GrpcGatewayTestSupport.anonymous;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.assertFullDuplexBidi;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.assertStatus;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.grpcService;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.http1Get;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.unary;
import static org.junit.Assert.assertEquals;

/**
 * KNOX-3402 matrix M9: a default topology ({@code default.app.topology.name}) is configured.
 * gRPC requests are routed by service name before {@code PortMappingHelperHandler} sees them, so
 * default-topology forwarding must not capture them, while non-gRPC requests without the
 * {@code /gateway/{topology}} prefix are still forwarded to the default topology.
 */
public class GatewayGrpcDefaultTopologyFuncTest {

  private static GrpcGatewayTestSupport support;
  private static Channel channel;

  @BeforeClass
  public static void setupSuite() throws Exception {
    support = new GrpcGatewayTestSupport("d9.Echo", "o9.Echo");
    support.getConfig().setDefaultTopologyName("dflt");
    support.writeTopology("dflt", anonymous(), grpcService(support.backendUrl(), "d9.Echo"));
    support.writeTopology("other", anonymous(), grpcService(support.backendUrl(), "o9.Echo"));
    support.startGateway();
    channel = support.channel(support.gatewayPort());
  }

  @AfterClass
  public static void cleanupSuite() throws Exception {
    if (support != null) {
      support.close();
    }
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM9GrpcToNonDefaultTopologyIsNotCapturedByDefault() throws Exception {
    assertEquals("o9.Echo:hello|user=anonymous|auth=false", unary(channel, "o9.Echo", "hello"));
    assertFullDuplexBidi(channel, "o9.Echo");
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM9GrpcToDefaultTopologyService() throws Exception {
    assertEquals("d9.Echo:hello|user=anonymous|auth=false", unary(channel, "d9.Echo", "hello"));
    assertFullDuplexBidi(channel, "d9.Echo");
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM9UnknownGrpcServiceIsNotForwardedToDefault() {
    assertStatus(Status.Code.UNIMPLEMENTED, () -> unary(channel, "nobody.Echo", "hello"));
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM9NonGrpcRequestsStillUseDefaultTopology() throws Exception {
    // Reaching the GRPCTEST dispatch (415 for a non-gRPC request) shows the request was forwarded
    // into the default topology's chain; an unforwarded path would be a 404.
    assertEquals(415, http1Get(support.gatewayPort(), "/grpctest/d9.Echo/Unary"));
    assertEquals(415, http1Get(support.gatewayPort(), "/gateway/other/grpctest/o9.Echo/Unary"));
  }
}
