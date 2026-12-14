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
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.grpc.stub.ServerCalls;
import org.apache.knox.gateway.services.ServiceType;
import org.apache.knox.gateway.services.security.KeystoreService;
import org.apache.knox.gateway.util.X509CertificateUtil;
import org.apache.knox.test.TestUtils;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import java.io.File;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.apache.knox.gateway.GrpcGatewayTestSupport.anonymous;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.assertStatus;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.echoService;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.grpcService;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.method;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.unary;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * TLS to gRPC backends ({@code grpcs://}) uses the gateway's HTTP client truststore and, with
 * {@code useTwoWaySsl}, presents the gateway identity, like the HTTP dispatch.
 */
public class GatewayGrpcBackendTlsFuncTest {

  private static final String PEER_SERVICE = "tls.Peer";
  private static final List<Server> backends = new ArrayList<>();
  private static GrpcGatewayTestSupport support;
  private static Channel gateway;

  @BeforeClass
  public static void setupSuite() throws Exception {
    support = new GrpcGatewayTestSupport();
    final KeyPair trustedKey = keyPair();
    final X509Certificate trustedCert = certificate(trustedKey);
    final KeyPair untrustedKey = keyPair();
    final X509Certificate untrustedCert = certificate(untrustedKey);

    final File truststore = new File(support.getConfig().getGatewaySecurityDir(), "backend-trust-" + UUID.randomUUID() + ".jks");
    // No password alias: the keystore service uses the master secret.
    X509CertificateUtil.writeCertificateToJks(trustedCert, truststore, "password");
    support.getConfig().setHttpClientTruststorePath(truststore.getAbsolutePath());
    support.getConfig().setHttpClientTruststoreType("JKS");

    final int oneWay = backend(SslContextBuilder.forServer(trustedKey.getPrivate(), trustedCert));
    final int mutual = backend(SslContextBuilder.forServer(trustedKey.getPrivate(), trustedCert)
        .clientAuth(ClientAuth.REQUIRE).trustManager(InsecureTrustManagerFactory.INSTANCE));
    final int untrusted = backend(SslContextBuilder.forServer(untrustedKey.getPrivate(), untrustedCert));

    support.writeTopology("tls", anonymous(), grpcService("grpcs://localhost:" + oneWay, "tls.Echo,tls.Peer"));
    support.writeTopology("mtls", anonymous(), grpcService("grpcs://localhost:" + mutual, "mtls.Echo,mtls.Peer",
        "useTwoWaySsl", "true"));
    support.writeTopology("mtlsnocert", anonymous(), grpcService("grpcs://localhost:" + mutual, "mtlsnocert.Echo"));
    support.writeTopology("untrusted", anonymous(), grpcService("grpcs://localhost:" + untrusted, "untrusted.Echo"));
    support.startGateway();
    gateway = support.channel(support.gatewayPort());
  }

  @AfterClass
  public static void cleanupSuite() throws Exception {
    for (Server backend : backends) {
      backend.shutdownNow();
    }
    if (support != null) {
      support.close();
    }
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testTlsBackendTrustedThroughGatewayTruststore() {
    assertTrue(unary(gateway, "tls.Echo", "hello").startsWith("tls.Echo:hello|"));
    assertEquals("no client certificate", unary(gateway, PEER_SERVICE, "Who", ""));
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testTwoWaySslPresentsGatewayIdentity() throws Exception {
    final KeystoreService keystores = support.getGatewayServices().getService(ServiceType.KEYSTORE_SERVICE);
    final X509Certificate identity = (X509Certificate) keystores.getKeystoreForGateway()
        .getCertificate(support.getConfig().getIdentityKeyAlias());
    assertEquals(identity.getSubjectX500Principal().getName(), unary(gateway, "mtls.Peer", "Who", ""));
    assertTrue(unary(gateway, "mtls.Echo", "hello").startsWith("mtls.Echo:hello|"));
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testClientCertificateRequiredWithoutTwoWaySsl() {
    assertStatus(Status.Code.UNAVAILABLE, () -> unary(gateway, "mtlsnocert.Echo", "hello"));
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testUntrustedBackendCertificateRejected() {
    assertStatus(Status.Code.UNAVAILABLE, () -> unary(gateway, "untrusted.Echo", "hello"));
  }

  private static int backend(SslContextBuilder ssl) throws Exception {
    final Server server = NettyServerBuilder.forPort(0)
        .sslContext(GrpcSslContexts.configure(ssl).build())
        .addService(echoService("tls.Echo"))
        .addService(echoService("mtls.Echo"))
        .addService(echoService("mtlsnocert.Echo"))
        .addService(echoService("untrusted.Echo"))
        .addService(peerService(PEER_SERVICE))
        .addService(peerService("mtls.Peer"))
        .build()
        .start();
    backends.add(server);
    return server.getPort();
  }

  /* Answers Who with the subject of the client certificate the backend saw. */
  private static ServerServiceDefinition peerService(String service) {
    final io.grpc.Context.Key<String> peer = io.grpc.Context.key("peer");
    final ServerServiceDefinition definition = ServerServiceDefinition.builder(service)
        .addMethod(method(service, "Who", MethodDescriptor.MethodType.UNARY),
            ServerCalls.asyncUnaryCall((request, responses) -> {
              responses.onNext(peer.get());
              responses.onCompleted();
            }))
        .build();
    return ServerInterceptors.intercept(definition, new ServerInterceptor() {
      @Override
      public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers,
                                                         ServerCallHandler<Q, R> next) {
        final SSLSession session = call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION);
        String subject;
        try {
          subject = ((X509Certificate) session.getPeerCertificates()[0]).getSubjectX500Principal().getName();
        } catch (SSLPeerUnverifiedException e) {
          subject = "no client certificate";
        }
        return io.grpc.Contexts.interceptCall(io.grpc.Context.current().withValue(peer, subject), call, headers, next);
      }
    });
  }

  private static KeyPair keyPair() throws Exception {
    final KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    return generator.generateKeyPair();
  }

  private static X509Certificate certificate(KeyPair key) {
    return X509CertificateUtil.generateCertificate("CN=localhost,OU=Test,O=Knox", key, 1, "SHA256withRSA");
  }
}
