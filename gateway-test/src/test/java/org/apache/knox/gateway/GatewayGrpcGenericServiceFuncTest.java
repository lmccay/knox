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
import static org.apache.knox.gateway.GrpcGatewayTestSupport.unary;
import static org.junit.Assert.assertEquals;

/**
 * The shipped generic {@code GRPC} service definition: the gRPC service names come from the
 * topology's {@code grpc.services} param, since the definition has none.
 */
public class GatewayGrpcGenericServiceFuncTest {

  private static GrpcGatewayTestSupport support;
  private static Channel gateway;

  @BeforeClass
  public static void setupSuite() throws Exception {
    support = new GrpcGatewayTestSupport("helloworld.Greeter", "routeguide.RouteGuide", "other.Unlisted");
    support.writeTopology("generic", anonymous(), "<service><role>GRPC</role><url>" + support.backendUrl() + "</url>"
        + "<param><name>grpc.services</name><value>helloworld.Greeter, routeguide.RouteGuide</value></param>"
        + "</service>");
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
  public void testTopologyNamedServicesAreProxied() throws Exception {
    assertEquals("helloworld.Greeter:hi|user=anonymous|auth=false", unary(gateway, "helloworld.Greeter", "hi"));
    assertEquals("routeguide.RouteGuide:hi|user=anonymous|auth=false", unary(gateway, "routeguide.RouteGuide", "hi"));
    assertFullDuplexBidi(gateway, "helloworld.Greeter");
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testUnlistedServiceIsUnimplemented() {
    assertStatus(Status.Code.UNIMPLEMENTED, () -> unary(gateway, "other.Unlisted", "hi"));
  }
}
