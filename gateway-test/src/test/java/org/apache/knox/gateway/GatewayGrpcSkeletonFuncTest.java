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

import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientInterceptors;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import org.apache.commons.io.FileUtils;
import org.apache.knox.gateway.services.DefaultGatewayServices;
import org.apache.knox.test.TestUtils;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedTrustManager;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * KNOX-3402 Phase 0 skeleton: proxies gRPC through a real {@link GatewayServer} with HTTP/2 enabled,
 * the real routing handler, and real provider chains, to a plaintext gRPC backend.
 * <p>
 * Each topology covers one compatibility-matrix variant that can share a gateway instance:
 * <ul>
 *   <li>M1 {@code m1}: Anonymous authentication + Default identity assertion</li>
 *   <li>M3 {@code m3}: Shiro (LDAP) Basic authentication + Default identity assertion</li>
 *   <li>M4 {@code m4}: M3 + AclsAuthz</li>
 *   <li>M8 {@code m8}: Anonymous + webappsec CSRF (expected to fail)</li>
 *   <li>M13 {@code m13u}: Anonymous, backend unreachable (baseline)</li>
 *   <li>{@code defaults}: gRPC service names taken from the service definition</li>
 * </ul>
 * M11 (HTTP/1.1 on the same connector) is covered by {@link #testM11Http1StillServedOnHttp2Connector}.
 */
public class GatewayGrpcSkeletonFuncTest {

  private static final long TIMEOUT_SECONDS = 20;

  private static final Metadata.Key<String> IDENTITY_KEY =
      Metadata.Key.of("x-knox-effective-user", Metadata.ASCII_STRING_MARSHALLER);
  private static final Metadata.Key<String> AUTHORIZATION_KEY =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
  private static final Context.Key<Metadata> HEADERS = Context.key("backend-request-headers");
  private static final MethodDescriptor.Marshaller<String> STRING = new StringMarshaller();

  private static final GatewayTestDriver driver = new GatewayTestDriver();
  private static GatewayTestConfig config;
  private static GatewayServer gateway;
  private static Server backend;
  private static ManagedChannel channel;
  private static int gatewayPort;

  @BeforeClass
  public static void setupSuite() throws Exception {
    driver.setupLdap(0);

    backend = NettyServerBuilder.forPort(0)
        .addService(echoService("test.Echo"))
        .addService(echoService("m1.Echo"))
        .addService(echoService("m3.Echo"))
        .addService(echoService("m4.Echo"))
        .addService(echoService("m8.Echo"))
        .build()
        .start();
    final String backendUrl = "grpc://localhost:" + backend.getPort();
    final String unreachableUrl = "grpc://localhost:" + findClosedPort();

    final File gatewayDir = new File(new File(System.getProperty("user.dir"), "target"), "gateway-home-" + UUID.randomUUID());
    config = new GatewayTestConfig();
    config.setGatewayHomeDir(gatewayDir.getAbsolutePath());
    config.setSSLEnabled(true);
    config.setHttp2Enabled(true);
    for (String dir : new String[] {config.getGatewayTopologyDir(), config.getGatewayDescriptorsDir(),
        config.getGatewayProvidersConfigDir(), config.getGatewayDeploymentDir(), config.getGatewaySecurityDir()}) {
      assertTrue(new File(dir).mkdirs() || new File(dir).isDirectory());
    }
    setupServiceDefinitions(gatewayDir);

    final String ldapUrl = driver.getLdapUrl();
    writeTopology("m1", anonymous(), grpcService(backendUrl, "m1.Echo"));
    writeTopology("m3", shiro(ldapUrl), grpcService(backendUrl, "m3.Echo"));
    writeTopology("m4", shiro(ldapUrl) + acls("hdfs;*;*"), grpcService(backendUrl, "m4.Echo"));
    writeTopology("m8", anonymous() + csrf(), grpcService(backendUrl, "m8.Echo"));
    writeTopology("m13u", anonymous(), grpcService(unreachableUrl, "m13u.Echo"));
    writeTopology("defaults", anonymous(), grpcService(backendUrl, null));

    final DefaultGatewayServices services = new DefaultGatewayServices();
    final Map<String, String> options = new HashMap<>();
    options.put("persist-master", "false");
    options.put("master", "password");
    services.init(config, options);
    gateway = GatewayServer.startGateway(config, services);
    gatewayPort = gateway.getAddresses()[0].getPort();

    channel = NettyChannelBuilder.forAddress("localhost", gatewayPort)
        .sslContext(GrpcSslContexts.forClient().trustManager(new TrustAllManager()).build())
        .build();
  }

  @AfterClass
  public static void cleanupSuite() throws Exception {
    if (channel != null) {
      channel.shutdownNow();
    }
    if (gateway != null) {
      gateway.stop();
    }
    if (backend != null) {
      backend.shutdownNow();
    }
    driver.cleanup();
    FileUtils.deleteQuietly(new File(config.getGatewayHomeDir()));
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
    assertEquals("m1.Echo:hello|user=anonymous|auth=false", unary(withHeaders(spoofed), "m1.Echo", "hello"));
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testUnknownServiceIsUnimplemented() {
    assertStatus(Status.Code.UNIMPLEMENTED, () -> unary(channel, "nobody.Echo", "hello"));
  }

  /* ---------------------------------------------------------------- M3 */

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM3BasicAuthentication() throws Exception {
    // The client's Authorization header authenticates at the gateway and is not forwarded.
    assertEquals("m3.Echo:hello|user=hdfs|auth=false", unary(basic("hdfs", "hdfs-password"), "m3.Echo", "hello"));
    assertFullDuplexBidi(basic("hdfs", "hdfs-password"), "m3.Echo");
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM3MissingOrBadCredentialsAreUnauthenticated() {
    assertStatus(Status.Code.UNAUTHENTICATED, () -> unary(channel, "m3.Echo", "hello"));
    assertStatus(Status.Code.UNAUTHENTICATED, () -> unary(basic("hdfs", "wrong"), "m3.Echo", "hello"));
  }

  /* ---------------------------------------------------------------- M4 */

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM4AclAllowsAndDenies() throws Exception {
    assertEquals("m4.Echo:hello|user=hdfs|auth=false", unary(basic("hdfs", "hdfs-password"), "m4.Echo", "hello"));
    assertFullDuplexBidi(basic("hdfs", "hdfs-password"), "m4.Echo");
    assertStatus(Status.Code.PERMISSION_DENIED, () -> unary(basic("hive", "hive-password"), "m4.Echo", "hello"));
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
    final SSLContext ssl = SSLContext.getInstance("TLS");
    ssl.init(null, new javax.net.ssl.TrustManager[] {new TrustAllManager()}, new SecureRandom());
    final HttpsURLConnection connection = (HttpsURLConnection)
        new URL("https://localhost:" + gatewayPort + "/gateway/m1/grpctest/m1.Echo/Unary").openConnection();
    connection.setSSLSocketFactory(ssl.getSocketFactory());
    connection.setHostnameVerifier((host, session) -> true);
    assertEquals(415, connection.getResponseCode());
    connection.disconnect();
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

  /* ---------------------------------------------------------------- helpers */

  private static void assertFullDuplexBidi(Channel target, String service) throws InterruptedException {
    final BlockingQueue<String> received = new LinkedBlockingQueue<>();
    final CountDownLatch done = new CountDownLatch(1);
    final AtomicReference<Throwable> error = new AtomicReference<>();
    final StreamObserver<String> requests = ClientCalls.asyncBidiStreamingCall(
        target.newCall(method(service, "Bidi", MethodDescriptor.MethodType.BIDI_STREAMING), callOptions()),
        new StreamObserver<String>() {
          @Override
          public void onNext(String value) {
            received.add(value);
          }

          @Override
          public void onError(Throwable t) {
            error.set(t);
            done.countDown();
          }

          @Override
          public void onCompleted() {
            done.countDown();
          }
        });
    // Each response must arrive before the next request is sent and before the client half-closes,
    // which fails if anything between client and backend buffers the stream.
    for (String message : new String[] {"a", "b", "c"}) {
      requests.onNext(message);
      assertEquals("bidi:" + message, received.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }
    requests.onCompleted();
    assertTrue("bidi call did not complete", done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    if (error.get() != null) {
      throw new AssertionError("bidi call failed", error.get());
    }
  }

  private static String unary(Channel target, String service, String request) {
    return unary(target, service, "Unary", request);
  }

  private static String unary(Channel target, String service, String methodName, String request) {
    return ClientCalls.blockingUnaryCall(target, method(service, methodName, MethodDescriptor.MethodType.UNARY),
        callOptions(), request);
  }

  private static CallOptions callOptions() {
    return CallOptions.DEFAULT.withDeadlineAfter(TIMEOUT_SECONDS, TimeUnit.SECONDS);
  }

  private static Channel withHeaders(Metadata headers) {
    return ClientInterceptors.intercept(channel, MetadataUtils.newAttachHeadersInterceptor(headers));
  }

  private static Channel basic(String user, String password) {
    final Metadata headers = new Metadata();
    headers.put(AUTHORIZATION_KEY, "Basic " + Base64.getEncoder().encodeToString(
        (user + ":" + password).getBytes(StandardCharsets.UTF_8)));
    return withHeaders(headers);
  }

  private static StatusRuntimeException expectFailure(Runnable call) {
    try {
      call.run();
    } catch (StatusRuntimeException e) {
      return e;
    }
    fail("expected the call to fail");
    return null;
  }

  private static Status.Code statusOf(Runnable call) {
    try {
      call.run();
      return Status.Code.OK;
    } catch (StatusRuntimeException e) {
      return e.getStatus().getCode();
    }
  }

  private static void assertStatus(Status.Code expected, Runnable call) {
    assertEquals(expected, expectFailure(call).getStatus().getCode());
  }

  private static MethodDescriptor<String, String> method(String service, String name, MethodDescriptor.MethodType type) {
    return MethodDescriptor.<String, String>newBuilder()
        .setType(type)
        .setFullMethodName(MethodDescriptor.generateFullMethodName(service, name))
        .setRequestMarshaller(STRING)
        .setResponseMarshaller(STRING)
        .build();
  }

  /* Backend: Unary echoes with the identity and authorization it received, Bidi echoes each
   * message as it arrives, Fail returns NOT_FOUND. */
  private static ServerServiceDefinition echoService(String service) {
    final ServerServiceDefinition definition = ServerServiceDefinition.builder(service)
        .addMethod(method(service, "Unary", MethodDescriptor.MethodType.UNARY),
            ServerCalls.asyncUnaryCall((request, responses) -> {
              final Metadata headers = HEADERS.get();
              responses.onNext(service + ":" + request + "|user=" + headers.get(IDENTITY_KEY)
                  + "|auth=" + (headers.get(AUTHORIZATION_KEY) != null));
              responses.onCompleted();
            }))
        .addMethod(method(service, "Bidi", MethodDescriptor.MethodType.BIDI_STREAMING),
            ServerCalls.asyncBidiStreamingCall(responses -> new StreamObserver<String>() {
              @Override
              public void onNext(String value) {
                responses.onNext("bidi:" + value);
              }

              @Override
              public void onError(Throwable t) {
                // client went away
              }

              @Override
              public void onCompleted() {
                responses.onCompleted();
              }
            }))
        .addMethod(method(service, "Fail", MethodDescriptor.MethodType.UNARY),
            ServerCalls.asyncUnaryCall((request, responses) ->
                responses.onError(Status.NOT_FOUND.withDescription("no such thing: " + request).asRuntimeException())))
        .build();
    return ServerInterceptors.intercept(definition, new HeaderCapture());
  }

  private static void setupServiceDefinitions(File gatewayDir) throws IOException {
    final File servicesDir = new File(gatewayDir, "services");
    FileUtils.copyDirectory(new File(config.getGatewayServicesDir()), servicesDir);
    final File definitionDir = new File(servicesDir, "grpctest/1.0.0");
    assertTrue(definitionDir.mkdirs());
    try (InputStream in = GatewayGrpcSkeletonFuncTest.class.getResourceAsStream(
        "GatewayGrpcSkeletonFuncTest/grpctest-service.xml")) {
      FileUtils.copyInputStreamToFile(in, new File(definitionDir, "service.xml"));
    }
    config.setGatewayServicesDir(servicesDir.getAbsolutePath());
  }

  private static void writeTopology(String name, String providers, String service) throws IOException {
    final String topology = "<topology><gateway>" + providers + "</gateway>" + service + "</topology>";
    FileUtils.writeStringToFile(new File(config.getGatewayTopologyDir(), name + ".xml"), topology, StandardCharsets.UTF_8);
  }

  private static String grpcService(String url, String grpcServices) {
    final String param = grpcServices == null ? ""
        : "<param><name>grpc.services</name><value>" + grpcServices + "</value></param>";
    return "<service><role>GRPCTEST</role><url>" + url + "</url>" + param + "</service>";
  }

  private static String anonymous() {
    return "<provider><role>authentication</role><name>Anonymous</name><enabled>true</enabled></provider>"
        + "<provider><role>identity-assertion</role><name>Default</name><enabled>true</enabled></provider>";
  }

  private static String shiro(String ldapUrl) {
    return "<provider><role>authentication</role><name>ShiroProvider</name><enabled>true</enabled>"
        + param("main.ldapRealm", "org.apache.knox.gateway.shirorealm.KnoxLdapRealm")
        + param("main.ldapRealm.userDnTemplate", "uid={0},ou=people,dc=hadoop,dc=apache,dc=org")
        + param("main.ldapRealm.contextFactory.url", ldapUrl)
        + param("main.ldapRealm.contextFactory.authenticationMechanism", "simple")
        + param("urls./**", "authcBasic")
        + "</provider>"
        + "<provider><role>identity-assertion</role><name>Default</name><enabled>true</enabled></provider>";
  }

  private static String acls(String acl) {
    return "<provider><role>authorization</role><name>AclsAuthz</name><enabled>true</enabled>"
        + param("grpctest.acl", acl) + "</provider>";
  }

  private static String csrf() {
    return "<provider><role>webappsec</role><name>WebAppSec</name><enabled>true</enabled>"
        + param("csrf.enabled", "true") + "</provider>";
  }

  private static String param(String name, String value) {
    return "<param><name>" + name + "</name><value>" + value + "</value></param>";
  }

  private static int findClosedPort() throws IOException {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  private static final class HeaderCapture implements ServerInterceptor {
    @Override
    public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers,
                                                       ServerCallHandler<Q, R> next) {
      return Contexts.interceptCall(Context.current().withValue(HEADERS, headers), call, headers, next);
    }
  }

  private static final class StringMarshaller implements MethodDescriptor.Marshaller<String> {
    @Override
    public InputStream stream(String value) {
      return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public String parse(InputStream stream) {
      try {
        return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  }

  /* Test-only: the gateway uses a generated self-signed certificate. */
  private static final class TrustAllManager extends X509ExtendedTrustManager {
    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) {
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) {
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) {
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) {
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
      return new X509Certificate[0];
    }
  }
}
