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

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import static org.apache.knox.gateway.GrpcGatewayTestSupport.anonymous;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.assertFullDuplexBidi;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.assertStatus;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.findFreePort;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.grpcService;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.http1Get;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.unary;
import static org.junit.Assert.assertEquals;

/**
 * KNOX-3402 matrix M10: topology {@code m10} is port mapped to its own connector (D6). Its gRPC
 * services resolve only on that port; on that port only its services resolve. The routing
 * handler's rewrite to {@code /gateway/m10/...} must not be rewritten again by
 * {@code PortMappingHelperHandler}, and must land on the virtual-host-bound context.
 */
public class GatewayGrpcPortMappingFuncTest {

  private static GrpcGatewayTestSupport support;
  private static int mappedPort;
  private static Channel mapped;
  private static Channel main;

  @BeforeClass
  public static void setupSuite() throws Exception {
    support = new GrpcGatewayTestSupport("p10.Echo", "q10.Echo");
    mappedPort = findFreePort();
    final ConcurrentMap<String, Integer> mappings = new ConcurrentHashMap<>();
    mappings.put("m10", mappedPort);
    support.getConfig().setGatewayPortMappingEnabled(true);
    support.getConfig().setTopologyPortMapping(mappings);
    support.writeTopology("m10", anonymous(), grpcService(support.backendUrl(), "p10.Echo"));
    support.writeTopology("plain", anonymous(), grpcService(support.backendUrl(), "q10.Echo"));
    support.startGateway();
    mapped = support.channel(mappedPort);
    main = support.channel(support.gatewayPort());
  }

  @AfterClass
  public static void cleanupSuite() throws Exception {
    if (support != null) {
      support.close();
    }
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM10GrpcOnMappedPort() throws Exception {
    assertEquals("p10.Echo:hello|user=anonymous|auth=false", unary(mapped, "p10.Echo", "hello"));
    assertFullDuplexBidi(mapped, "p10.Echo");
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM10MappedTopologyServiceNotOnGatewayPort() {
    assertStatus(Status.Code.UNIMPLEMENTED, () -> unary(main, "p10.Echo", "hello"));
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM10OtherTopologyServiceNotOnMappedPort() {
    assertStatus(Status.Code.UNIMPLEMENTED, () -> unary(mapped, "q10.Echo", "hello"));
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM10UnmappedTopologyOnGatewayPort() throws Exception {
    assertEquals("q10.Echo:hello|user=anonymous|auth=false", unary(main, "q10.Echo", "hello"));
    assertFullDuplexBidi(main, "q10.Echo");
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM10NonGrpcPortMappingUnchanged() throws Exception {
    // Port mapping still prepends /gateway/m10 for non-gRPC requests, and accepts the full path.
    assertEquals(415, http1Get(mappedPort, "/grpctest/p10.Echo/Unary"));
    assertEquals(415, http1Get(mappedPort, "/gateway/m10/grpctest/p10.Echo/Unary"));
  }
}
