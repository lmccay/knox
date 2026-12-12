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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.apache.knox.gateway.GrpcGatewayTestSupport.TIMEOUT_SECONDS;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.anonymous;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.assertFullDuplexBidi;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.grpcService;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.statusOf;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.unary;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

/**
 * KNOX-3402 Phase 1: cleartext HTTP/2 (h2c) when SSL is disabled. With
 * {@code gateway.http2.cleartext.enabled}, gRPC plaintext clients (h2c prior knowledge) are proxied
 * and HTTP/1.1 is still served on the same port. Without it, the connector stays HTTP/1.1 only.
 */
public class GatewayGrpcCleartextFuncTest {

  private static GrpcGatewayTestSupport cleartext;
  private static GrpcGatewayTestSupport http1Only;
  private static Channel cleartextChannel;
  private static Channel http1OnlyChannel;

  @BeforeClass
  public static void setupSuite() throws Exception {
    cleartext = new GrpcGatewayTestSupport("c1.Echo");
    cleartext.getConfig().setSSLEnabled(false);
    cleartext.getConfig().setHttp2CleartextEnabled(true);
    cleartext.writeTopology("c1", anonymous(), grpcService(cleartext.backendUrl(), "c1.Echo"));
    cleartext.startGateway();
    cleartextChannel = cleartext.plaintextChannel(cleartext.gatewayPort());

    http1Only = new GrpcGatewayTestSupport("c2.Echo");
    http1Only.getConfig().setSSLEnabled(false);
    http1Only.writeTopology("c2", anonymous(), grpcService(http1Only.backendUrl(), "c2.Echo"));
    http1Only.startGateway();
    http1OnlyChannel = http1Only.plaintextChannel(http1Only.gatewayPort());
  }

  @AfterClass
  public static void cleanupSuite() throws Exception {
    if (cleartext != null) {
      cleartext.close();
    }
    if (http1Only != null) {
      http1Only.close();
    }
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testGrpcOverCleartextHttp2() throws Exception {
    assertEquals("c1.Echo:hello|user=anonymous|auth=false", unary(cleartextChannel, "c1.Echo", "hello"));
    assertFullDuplexBidi(cleartextChannel, "c1.Echo");
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testHttp1StillServedWithCleartextHttp2() throws Exception {
    assertEquals(415, http1Get(cleartext.gatewayPort(), "/gateway/c1/grpctest/c1.Echo/Unary"));
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testNoCleartextHttp2UnlessEnabled() throws Exception {
    assertNotEquals(Status.Code.OK, statusOf(() -> unary(http1OnlyChannel, "c2.Echo", "hello")));
    assertEquals(415, http1Get(http1Only.gatewayPort(), "/gateway/c2/grpctest/c2.Echo/Unary"));
  }

  private static int http1Get(int port, String path) throws Exception {
    final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    final HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
        .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
        .GET()
        .build();
    return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
  }
}
