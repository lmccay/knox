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

import org.apache.knox.gateway.grpc.GrpcRouteRegistry.Resolution;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class GrpcRouteRegistryTest {

  private static final int GATEWAY_PORT = 8443;
  private static final int MAPPED_PORT = 9443;

  private static Map<String, String> routes(String name, String prefix) {
    return Collections.singletonMap(name, prefix);
  }

  @Test
  public void testUnknownServiceIsNotFound() {
    final GrpcRouteRegistry registry = new GrpcRouteRegistry(Collections.emptyMap());
    assertEquals(Resolution.Outcome.NOT_FOUND, registry.resolve("pkg.Svc", GATEWAY_PORT).getOutcome());
  }

  @Test
  public void testSingleTopologyIsFound() {
    final GrpcRouteRegistry registry = new GrpcRouteRegistry(Collections.emptyMap());
    registry.register("sandbox", routes("pkg.Svc", "/grpc"));
    final Resolution resolution = registry.resolve("pkg.Svc", GATEWAY_PORT);
    assertEquals(Resolution.Outcome.FOUND, resolution.getOutcome());
    assertEquals("sandbox", resolution.getRoute().getTopology());
    assertEquals("/grpc", resolution.getRoute().getPrefix());
  }

  @Test
  public void testSharedNameIsAmbiguousWithSortedCandidates() {
    final GrpcRouteRegistry registry = new GrpcRouteRegistry(Collections.emptyMap());
    registry.register("prod", routes("pkg.Svc", "/grpc"));
    registry.register("dev", routes("pkg.Svc", "/grpc"));
    final Resolution resolution = registry.resolve("pkg.Svc", GATEWAY_PORT);
    assertEquals(Resolution.Outcome.AMBIGUOUS, resolution.getOutcome());
    assertEquals(Arrays.asList("dev", "prod"), resolution.getCandidates());
  }

  @Test
  public void testUnregisterRemovesOnlyThatTopology() {
    final GrpcRouteRegistry registry = new GrpcRouteRegistry(Collections.emptyMap());
    registry.register("prod", routes("pkg.Svc", "/grpc"));
    registry.register("dev", routes("pkg.Svc", "/grpc"));
    assertTrue(registry.unregister("dev"));
    assertFalse(registry.unregister("dev"));
    assertEquals("prod", registry.resolve("pkg.Svc", GATEWAY_PORT).getRoute().getTopology());
    assertTrue(registry.unregister("prod"));
    assertEquals(Resolution.Outcome.NOT_FOUND, registry.resolve("pkg.Svc", GATEWAY_PORT).getOutcome());
  }

  @Test
  public void testReRegisterReplacesPreviousRoutes() {
    final GrpcRouteRegistry registry = new GrpcRouteRegistry(Collections.emptyMap());
    registry.register("sandbox", routes("pkg.Old", "/grpc"));
    registry.register("sandbox", routes("pkg.New", "/grpc"));
    assertEquals(Resolution.Outcome.NOT_FOUND, registry.resolve("pkg.Old", GATEWAY_PORT).getOutcome());
    assertEquals(Resolution.Outcome.FOUND, registry.resolve("pkg.New", GATEWAY_PORT).getOutcome());
  }

  @Test
  public void testPortMappedTopologyOnlyReachableOnItsPort() {
    final GrpcRouteRegistry registry = new GrpcRouteRegistry(Collections.singletonMap("Mapped", MAPPED_PORT));
    registry.register("Mapped", routes("pkg.Svc", "/grpc"));
    assertEquals(Resolution.Outcome.NOT_FOUND, registry.resolve("pkg.Svc", GATEWAY_PORT).getOutcome());
    final Resolution onPort = registry.resolve("pkg.Svc", MAPPED_PORT);
    assertEquals(Resolution.Outcome.FOUND, onPort.getOutcome());
    assertEquals("Mapped", onPort.getRoute().getTopology());
  }

  @Test
  public void testMappedPortDecidesTopologyOverOtherServers() {
    final GrpcRouteRegistry registry = new GrpcRouteRegistry(Collections.singletonMap("mapped", MAPPED_PORT));
    registry.register("mapped", routes("pkg.Svc", "/grpc"));
    registry.register("shared", routes("pkg.Svc", "/grpc"));
    // On the gateway port the port-mapped topology is unreachable, so the other one is the only match.
    assertEquals("shared", registry.resolve("pkg.Svc", GATEWAY_PORT).getRoute().getTopology());
    // On the mapped port only the mapped topology is considered.
    assertEquals("mapped", registry.resolve("pkg.Svc", MAPPED_PORT).getRoute().getTopology());
  }

  @Test
  public void testMappedPortDoesNotFallBackToOtherTopologies() {
    final GrpcRouteRegistry registry = new GrpcRouteRegistry(Collections.singletonMap("mapped", MAPPED_PORT));
    registry.register("other", routes("pkg.Svc", "/grpc"));
    assertEquals(Resolution.Outcome.NOT_FOUND, registry.resolve("pkg.Svc", MAPPED_PORT).getOutcome());
  }
}
