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
import io.grpc.ForwardingServerCall;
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
import org.apache.knox.gateway.services.GatewayServices;
import org.apache.knox.test.mock.MockServer;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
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
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * KNOX-3402 test harness: a plaintext gRPC echo backend, a real {@link GatewayServer} with TLS and
 * HTTP/2 enabled, and a grpc-java client. Each compatibility-matrix test class that needs its own
 * gateway-wide configuration creates one instance, adjusts {@link #getConfig()}, writes its
 * topologies and calls {@link #startGateway()}.
 * <p>
 * Every backend service {@code name} offers {@code Unary} (echoes the request with the identity
 * and authorization the backend received), {@code Bidi} (echoes each message as it arrives),
 * {@code Quiet} (server streaming with a silent gap) and {@code Fail} (returns {@code NOT_FOUND}).
 */
final class GrpcGatewayTestSupport implements AutoCloseable {

  static final long TIMEOUT_SECONDS = 20;

  static final Metadata.Key<String> IDENTITY_KEY =
      Metadata.Key.of("x-knox-effective-user", Metadata.ASCII_STRING_MARSHALLER);
  static final Metadata.Key<String> AUTHORIZATION_KEY =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
  static final Metadata.Key<String> SET_COOKIE_KEY =
      Metadata.Key.of("set-cookie", Metadata.ASCII_STRING_MARSHALLER);
  /** Sent by the backend on every response's headers, to exercise response header wrappers. */
  static final String BACKEND_COOKIE = "grpctest=1; Path=/";
  private static final Context.Key<Metadata> HEADERS = Context.key("backend-request-headers");
  private static final MethodDescriptor.Marshaller<String> STRING = new StringMarshaller();
  private static final ScheduledExecutorService SCHEDULER = Executors.newSingleThreadScheduledExecutor(runnable -> {
    final Thread thread = new Thread(runnable, "grpc-test-backend-scheduler");
    thread.setDaemon(true);
    return thread;
  });

  private final GatewayTestDriver driver = new GatewayTestDriver();
  private final List<ManagedChannel> channels = new ArrayList<>();
  private final GatewayTestConfig config;
  private final Server backend;
  private boolean ldapStarted;
  private MockServer httpBackend;
  private DefaultGatewayServices services;
  private GatewayServer gateway;

  GrpcGatewayTestSupport(String... backendServices) throws Exception {
    final NettyServerBuilder builder = NettyServerBuilder.forPort(0);
    for (String service : backendServices) {
      builder.addService(echoService(service));
    }
    backend = builder.build().start();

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
  }

  GatewayTestConfig getConfig() {
    return config;
  }

  String backendUrl() {
    return "grpc://localhost:" + backend.getPort();
  }

  String ldapUrl() throws Exception {
    if (!ldapStarted) {
      driver.setupLdap(0);
      ldapStarted = true;
    }
    return driver.getLdapUrl();
  }

  void writeTopology(String name, String providers, String service) throws IOException {
    final String topology = "<topology><gateway>" + providers + "</gateway>" + service + "</topology>";
    FileUtils.writeStringToFile(new File(config.getGatewayTopologyDir(), name + ".xml"), topology, StandardCharsets.UTF_8);
  }

  void startGateway() throws Exception {
    services = new DefaultGatewayServices();
    final Map<String, String> options = new HashMap<>();
    options.put("persist-master", "false");
    options.put("master", "password");
    services.init(config, options);
    gateway = GatewayServer.startGateway(config, services);
  }

  GatewayServices getGatewayServices() {
    return services;
  }

  int gatewayPort() {
    return gateway.getAddresses()[0].getPort();
  }

  /** A plaintext h2c (prior knowledge) channel to the given gateway port, closed with this harness. */
  ManagedChannel plaintextChannel(int port) {
    final ManagedChannel channel = NettyChannelBuilder.forAddress("localhost", port).usePlaintext().build();
    channels.add(channel);
    return channel;
  }

  /** Starts a mock HTTP/1.1 backend for HTTPTEST services; set expectations on {@link #httpBackend()}. */
  String startHttpBackend() throws Exception {
    httpBackend = new MockServer("httptest", true);
    return "http://localhost:" + httpBackend.getPort();
  }

  MockServer httpBackend() {
    return httpBackend;
  }

  /** A TLS (h2 via ALPN) channel to the given gateway port, closed with this harness. */
  ManagedChannel channel(int port) throws IOException {
    final ManagedChannel channel = NettyChannelBuilder.forAddress("localhost", port)
        .sslContext(GrpcSslContexts.forClient().trustManager(new TrustAllManager()).build())
        .build();
    channels.add(channel);
    return channel;
  }

  @Override
  public void close() throws Exception {
    channels.forEach(ManagedChannel::shutdownNow);
    if (gateway != null) {
      gateway.stop();
    }
    backend.shutdownNow();
    if (httpBackend != null) {
      httpBackend.stop();
    }
    if (ldapStarted) {
      driver.cleanup();
    }
    FileUtils.deleteQuietly(new File(config.getGatewayHomeDir()));
  }

  /* ---------------------------------------------------------------- client calls */

  /**
   * Calls {@code Quiet}: the backend sends "first", stays silent for {@code quietMillis}, then sends
   * "second" and completes. Returns the messages received, or throws the call's failure.
   */
  static List<String> quietServerStream(Channel target, String service, long quietMillis) {
    final List<String> received = new ArrayList<>();
    final Iterator<String> responses = ClientCalls.blockingServerStreamingCall(target,
        method(service, "Quiet", MethodDescriptor.MethodType.SERVER_STREAMING), callOptions(),
        Long.toString(quietMillis));
    responses.forEachRemaining(received::add);
    return received;
  }

  static String unary(Channel target, String service, String request) {
    return unary(target, service, "Unary", request);
  }

  static String unary(Channel target, String service, String methodName, String request) {
    return ClientCalls.blockingUnaryCall(target, method(service, methodName, MethodDescriptor.MethodType.UNARY),
        callOptions(), request);
  }

  /*
   * Each response must arrive before the next request is sent and before the client half-closes,
   * which fails if anything between client and backend buffers the stream.
   */
  static void assertFullDuplexBidi(Channel target, String service) throws InterruptedException {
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
    for (String message : new String[] {"a", "b", "c"}) {
      requests.onNext(message);
      final String response = received.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      if (response == null && error.get() != null) {
        throw new AssertionError("bidi call failed", error.get());
      }
      assertEquals("bidi:" + message, response);
    }
    requests.onCompleted();
    assertTrue("bidi call did not complete", done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    if (error.get() != null) {
      throw new AssertionError("bidi call failed", error.get());
    }
  }

  /** Captures the response headers the client receives on calls through the returned channel. */
  static Channel capturingResponseHeaders(Channel channel, AtomicReference<Metadata> headers) {
    return ClientInterceptors.intercept(channel,
        MetadataUtils.newCaptureMetadataInterceptor(headers, new AtomicReference<>()));
  }

  static Channel withHeaders(Channel channel, Metadata headers) {
    return ClientInterceptors.intercept(channel, MetadataUtils.newAttachHeadersInterceptor(headers));
  }

  static Channel withAuthorization(Channel channel, String authorization) {
    final Metadata headers = new Metadata();
    headers.put(AUTHORIZATION_KEY, authorization);
    return withHeaders(channel, headers);
  }

  static Channel basic(Channel channel, String user, String password) {
    return withAuthorization(channel, "Basic " + Base64.getEncoder().encodeToString(
        (user + ":" + password).getBytes(StandardCharsets.UTF_8)));
  }

  static StatusRuntimeException expectFailure(Runnable call) {
    try {
      call.run();
    } catch (StatusRuntimeException e) {
      return e;
    }
    fail("expected the call to fail");
    return null;
  }

  static Status.Code statusOf(Runnable call) {
    try {
      call.run();
      return Status.Code.OK;
    } catch (StatusRuntimeException e) {
      return e.getStatus().getCode();
    }
  }

  static void assertStatus(Status.Code expected, Runnable call) {
    assertEquals(expected, expectFailure(call).getStatus().getCode());
  }

  /** Plain HTTP/1.1 GET over TLS (negotiates http/1.1 via ALPN); returns the status code. */
  static int http1Get(int port, String path) throws Exception {
    final SSLContext ssl = trustAllSslContext();
    final HttpsURLConnection connection = (HttpsURLConnection) new URL("https://localhost:" + port + path).openConnection();
    connection.setSSLSocketFactory(ssl.getSocketFactory());
    connection.setHostnameVerifier((host, session) -> true);
    try {
      return connection.getResponseCode();
    } finally {
      connection.disconnect();
    }
  }

  static int findFreePort() throws IOException {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  /* ---------------------------------------------------------------- topology fragments */

  static String httpService(String url) {
    return "<service><role>HTTPTEST</role><url>" + url + "</url></service>";
  }

  /** A trust-all TLS context for clients of the gateway's self-signed certificate. */
  static SSLContext trustAllSslContext() throws Exception {
    final SSLContext ssl = SSLContext.getInstance("TLS");
    ssl.init(null, new TrustManager[] {new TrustAllManager()}, new SecureRandom());
    return ssl;
  }

  /** A GRPCTEST service; {@code grpcServices} null uses the definition's names. */
  static String grpcService(String url, String grpcServices) {
    final String param = grpcServices == null ? ""
        : "<param><name>grpc.services</name><value>" + grpcServices + "</value></param>";
    return "<service><role>GRPCTEST</role><url>" + url + "</url>" + param + "</service>";
  }

  /** A GRPCTEST service with additional service params, given as name/value pairs. */
  static String grpcService(String url, String grpcServices, String... params) {
    final StringBuilder extra = new StringBuilder();
    for (int i = 0; i + 1 < params.length; i += 2) {
      extra.append("<param><name>").append(params[i]).append("</name><value>").append(params[i + 1])
          .append("</value></param>");
    }
    return grpcService(url, grpcServices).replace("</service>", extra + "</service>");
  }

  static String anonymous() {
    return "<provider><role>authentication</role><name>Anonymous</name><enabled>true</enabled></provider>"
        + defaultIdentityAssertion();
  }

  static String shiro(String ldapUrl) {
    return "<provider><role>authentication</role><name>ShiroProvider</name><enabled>true</enabled>"
        + param("main.ldapRealm", "org.apache.knox.gateway.shirorealm.KnoxLdapRealm")
        + param("main.ldapRealm.userDnTemplate", "uid={0},ou=people,dc=hadoop,dc=apache,dc=org")
        + param("main.ldapRealm.contextFactory.url", ldapUrl)
        + param("main.ldapRealm.contextFactory.authenticationMechanism", "simple")
        + param("urls./**", "authcBasic")
        + "</provider>"
        + defaultIdentityAssertion();
  }

  /* JWT federation verified against the gateway's own signing key (no PEM or JWKS configured). */
  static String jwt() {
    return "<provider><role>federation</role><name>JWTProvider</name><enabled>true</enabled></provider>"
        + defaultIdentityAssertion();
  }

  static String acls(String acl) {
    return "<provider><role>authorization</role><name>AclsAuthz</name><enabled>true</enabled>"
        + param("grpctest.acl", acl) + "</provider>";
  }

  static String csrf() {
    return "<provider><role>webappsec</role><name>WebAppSec</name><enabled>true</enabled>"
        + param("csrf.enabled", "true") + "</provider>";
  }

  static String param(String name, String value) {
    return "<param><name>" + name + "</name><value>" + value + "</value></param>";
  }

  private static String defaultIdentityAssertion() {
    return "<provider><role>identity-assertion</role><name>Default</name><enabled>true</enabled></provider>";
  }

  /* ---------------------------------------------------------------- backend */

  private static CallOptions callOptions() {
    return CallOptions.DEFAULT.withDeadlineAfter(TIMEOUT_SECONDS, TimeUnit.SECONDS);
  }

  static MethodDescriptor<String, String> method(String service, String name, MethodDescriptor.MethodType type) {
    return MethodDescriptor.<String, String>newBuilder()
        .setType(type)
        .setFullMethodName(MethodDescriptor.generateFullMethodName(service, name))
        .setRequestMarshaller(STRING)
        .setResponseMarshaller(STRING)
        .build();
  }

  static ServerServiceDefinition echoService(String service) {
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
        .addMethod(method(service, "Quiet", MethodDescriptor.MethodType.SERVER_STREAMING),
            ServerCalls.asyncServerStreamingCall((request, responses) -> {
              responses.onNext("first");
              SCHEDULER.schedule(() -> {
                responses.onNext("second");
                responses.onCompleted();
              }, Long.parseLong(request), TimeUnit.MILLISECONDS);
            }))
        .addMethod(method(service, "Headers", MethodDescriptor.MethodType.UNARY),
            ServerCalls.asyncUnaryCall((request, responses) -> {
              // The metadata keys the backend received, sorted, without transport-owned ones.
              responses.onNext(new TreeSet<>(HEADERS.get().keys()).stream()
                  .filter(key -> !key.startsWith("grpc-") && !"user-agent".equals(key) && !"content-type".equals(key))
                  .collect(Collectors.joining(",")));
              responses.onCompleted();
            }))
        .addMethod(method(service, "Fail", MethodDescriptor.MethodType.UNARY),
            ServerCalls.asyncUnaryCall((request, responses) ->
                responses.onError(Status.NOT_FOUND.withDescription("no such thing: " + request).asRuntimeException())))
        .build();
    return ServerInterceptors.intercept(definition, new HeaderCapture());
  }

  private void setupServiceDefinitions(File gatewayDir) throws IOException {
    final File servicesDir = new File(gatewayDir, "services");
    FileUtils.copyDirectory(new File(config.getGatewayServicesDir()), servicesDir);
    for (String definition : new String[] {"grpctest", "httptest"}) {
      final File definitionDir = new File(servicesDir, definition + "/1.0.0");
      assertTrue(definitionDir.mkdirs());
      for (String file : new String[] {"service.xml", "rewrite.xml"}) {
        try (InputStream in = GrpcGatewayTestSupport.class.getResourceAsStream(
            "GatewayGrpcSkeletonFuncTest/" + definition + "-" + file)) {
          if (in != null) {
            FileUtils.copyInputStreamToFile(in, new File(definitionDir, file));
          }
        }
      }
    }
    config.setGatewayServicesDir(servicesDir.getAbsolutePath());
  }

  private static final class HeaderCapture implements ServerInterceptor {
    @Override
    public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers,
                                                       ServerCallHandler<Q, R> next) {
      final ServerCall<Q, R> withCookie = new ForwardingServerCall.SimpleForwardingServerCall<Q, R>(call) {
        @Override
        public void sendHeaders(Metadata responseHeaders) {
          responseHeaders.put(SET_COOKIE_KEY, BACKEND_COOKIE);
          super.sendHeaders(responseHeaders);
        }
      };
      return Contexts.interceptCall(Context.current().withValue(HEADERS, headers), withCookie, headers, next);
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
