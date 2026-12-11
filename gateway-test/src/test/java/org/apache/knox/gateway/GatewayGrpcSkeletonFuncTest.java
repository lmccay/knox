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
import io.grpc.StatusRuntimeException;
import org.apache.knox.gateway.services.ServiceType;
import org.apache.knox.gateway.services.security.token.JWTokenAttributesBuilder;
import org.apache.knox.gateway.services.security.token.JWTokenAuthority;
import org.apache.knox.test.TestUtils;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.concurrent.TimeUnit;

import static org.apache.knox.gateway.GrpcGatewayTestSupport.IDENTITY_KEY;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.acls;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.anonymous;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.assertFullDuplexBidi;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.assertStatus;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.basic;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.csrf;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.expectFailure;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.findFreePort;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.grpcJwtService;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.grpcService;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.http1Get;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.jwt;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.shiro;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.statusOf;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.unary;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.withAuthorization;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.withHeaders;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

/**
 * KNOX-3402 Phase 0 skeleton: proxies gRPC through a real {@link GatewayServer} with HTTP/2 enabled,
 * the real routing handler, and real provider chains, to a plaintext gRPC backend.
 * <p>
 * Each topology covers one compatibility-matrix variant that only differs by topology, so they
 * share one gateway instance:
 * <ul>
 *   <li>M1 {@code m1}: Anonymous authentication + Default identity assertion</li>
 *   <li>M3 {@code m3}: Shiro (LDAP) Basic authentication + Default identity assertion</li>
 *   <li>M4 {@code m4}: M3 + AclsAuthz</li>
 *   <li>M5 {@code m5}: JWT federation (bearer token) + Default identity assertion, on the GRPCJWTTEST
 *       definition (federation policy instead of authentication)</li>
 *   <li>M8 {@code m8}: Anonymous + webappsec CSRF (expected to fail)</li>
 *   <li>M13 {@code m13u}: Anonymous, backend unreachable (baseline)</li>
 *   <li>{@code defaults}: gRPC service names taken from the service definition</li>
 * </ul>
 * M6 (x-forwarded) is on by default in {@link GatewayTestConfig}, so every variant exercises it.
 * M11 (HTTP/1.1 on the same connector) is covered by {@link #testM11Http1StillServedOnHttp2Connector}.
 * Variants that need gateway-wide configuration have their own {@code GatewayGrpc*FuncTest} class.
 */
public class GatewayGrpcSkeletonFuncTest {

  private static GrpcGatewayTestSupport support;
  private static Channel channel;

  @BeforeClass
  public static void setupSuite() throws Exception {
    support = new GrpcGatewayTestSupport("test.Echo", "m1.Echo", "m3.Echo", "m4.Echo", "m5.Echo", "m8.Echo");
    final String backendUrl = support.backendUrl();
    final String ldapUrl = support.ldapUrl();
    support.writeTopology("m1", anonymous(), grpcService(backendUrl, "m1.Echo"));
    support.writeTopology("m3", shiro(ldapUrl), grpcService(backendUrl, "m3.Echo"));
    support.writeTopology("m4", shiro(ldapUrl) + acls("hdfs;*;*"), grpcService(backendUrl, "m4.Echo"));
    support.writeTopology("m5", jwt(), grpcJwtService(backendUrl, "m5.Echo"));
    support.writeTopology("m8", anonymous() + csrf(), grpcService(backendUrl, "m8.Echo"));
    support.writeTopology("m13u", anonymous(), grpcService("grpc://localhost:" + findFreePort(), "m13u.Echo"));
    support.writeTopology("defaults", anonymous(), grpcService(backendUrl, null));
    support.startGateway();
    channel = support.channel(support.gatewayPort());
  }

  @AfterClass
  public static void cleanupSuite() throws Exception {
    if (support != null) {
      support.close();
    }
  }

  /* ---------------------------------------------------------------- M1 */

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM1UnaryAnonymous() {
    assertEquals("m1.Echo:hello|user=anonymous|auth=false", unary(channel, "m1.Echo", "hello"));
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM1BidiIsFullDuplex() throws Exception {
    assertFullDuplexBidi(channel, "m1.Echo");
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testServiceNamesFromServiceDefinition() {
    assertEquals("test.Echo:hello|user=anonymous|auth=false", unary(channel, "test.Echo", "hello"));
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testSpoofedIdentityHeaderIsReplaced() {
    final Metadata spoofed = new Metadata();
    spoofed.put(IDENTITY_KEY, "admin");
    assertEquals("m1.Echo:hello|user=anonymous|auth=false", unary(withHeaders(channel, spoofed), "m1.Echo", "hello"));
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testUnknownServiceIsUnimplemented() {
    assertStatus(Status.Code.UNIMPLEMENTED, () -> unary(channel, "nobody.Echo", "hello"));
  }

  /* ---------------------------------------------------------------- M3 */

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM3BasicAuthentication() throws Exception {
    // The client's Authorization header authenticates at the gateway and is not forwarded.
    assertEquals("m3.Echo:hello|user=hdfs|auth=false",
        unary(basic(channel, "hdfs", "hdfs-password"), "m3.Echo", "hello"));
    assertFullDuplexBidi(basic(channel, "hdfs", "hdfs-password"), "m3.Echo");
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM3MissingOrBadCredentialsAreUnauthenticated() {
    assertStatus(Status.Code.UNAUTHENTICATED, () -> unary(channel, "m3.Echo", "hello"));
    assertStatus(Status.Code.UNAUTHENTICATED, () -> unary(basic(channel, "hdfs", "wrong"), "m3.Echo", "hello"));
  }

  /* ---------------------------------------------------------------- M4 */

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM4AclAllowsAndDenies() throws Exception {
    assertEquals("m4.Echo:hello|user=hdfs|auth=false",
        unary(basic(channel, "hdfs", "hdfs-password"), "m4.Echo", "hello"));
    assertFullDuplexBidi(basic(channel, "hdfs", "hdfs-password"), "m4.Echo");
    assertStatus(Status.Code.PERMISSION_DENIED,
        () -> unary(basic(channel, "hive", "hive-password"), "m4.Echo", "hello"));
  }

  /* ---------------------------------------------------------------- M5 */

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM5BearerToken() throws Exception {
    // The bearer token authenticates at the gateway and is not forwarded.
    final Channel bearer = withAuthorization(channel, "Bearer " + issueToken("guest"));
    assertEquals("m5.Echo:hello|user=guest|auth=false", unary(bearer, "m5.Echo", "hello"));
    assertFullDuplexBidi(bearer, "m5.Echo");
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM5MissingOrInvalidTokenIsUnauthenticated() throws Exception {
    assertStatus(Status.Code.UNAUTHENTICATED, () -> unary(channel, "m5.Echo", "hello"));
    final String token = issueToken("guest");
    final String tampered = token.substring(0, token.lastIndexOf('.') + 1) + "invalid-signature";
    assertStatus(Status.Code.UNAUTHENTICATED,
        () -> unary(withAuthorization(channel, "Bearer " + tampered), "m5.Echo", "hello"));
  }

  /* ---------------------------------------------------------------- M8 */

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM8CsrfRejectsGrpc() {
    // Expected incompatibility: CSRF requires a header gRPC clients do not send.
    final Status.Code code = statusOf(() -> unary(channel, "m8.Echo", "hello"));
    assertNotEquals(Status.Code.OK, code);
  }

  /* ---------------------------------------------------------------- M11 */

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM11Http1StillServedOnHttp2Connector() throws Exception {
    // A plain HTTP/1.1 client negotiates http/1.1 over ALPN and reaches the provider chain; the
    // gRPC dispatch rejects the non-gRPC request with 415.
    assertEquals(415, http1Get(support.gatewayPort(), "/gateway/m1/grpctest/m1.Echo/Unary"));
  }

  /* ---------------------------------------------------------------- M13 (baseline) */

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM13BackendStatusIsPropagated() {
    final StatusRuntimeException e = expectFailure(() -> unary(channel, "m1.Echo", "Fail", "thing"));
    assertEquals(Status.Code.NOT_FOUND, e.getStatus().getCode());
    assertEquals("no such thing: thing", e.getStatus().getDescription());
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM13UnreachableBackendIsUnavailable() {
    assertStatus(Status.Code.UNAVAILABLE, () -> unary(channel, "m13u.Echo", "hello"));
  }

  private static String issueToken(String user) throws Exception {
    final JWTokenAuthority authority = support.getGatewayServices().getService(ServiceType.TOKEN_SERVICE);
    return authority.issueToken(new JWTokenAttributesBuilder()
        .setUserName(user)
        .setAlgorithm("RS256")
        .setExpires(System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(5))
        .build()).toString();
  }
}
