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

import org.apache.knox.test.TestUtils;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.apache.knox.gateway.GrpcGatewayTestSupport.anonymous;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.httpService;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.trustAllSslContext;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * KNOX-3402 Phase 1: HTTP/2 on the gateway's TLS connector for ordinary (non-gRPC) services.
 * The same request over h2 and HTTP/1.1 reaches the backend through the default dispatch with
 * the same result and the same connector customization. A connector whose cipher configuration
 * leaves no suite HTTP/2 allows logs a warning.
 */
public class GatewayHttp2FuncTest {

  private static final String GATEWAY_LOGGER = "org.apache.knox.gateway";
  /* Block-listed for HTTP/2 by RFC 7540 9.2 (CBC mode). */
  private static final String HTTP2_BLOCKED_CIPHER = "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA256";

  private static final List<String> warnings = Collections.synchronizedList(new ArrayList<>());
  private static GrpcGatewayTestSupport support;
  private static GrpcGatewayTestSupport blockedCiphers;
  private static AbstractAppender appender;
  private static Level originalLevel;

  @BeforeClass
  public static void setupSuite() throws Exception {
    support = new GrpcGatewayTestSupport();
    support.writeTopology("web", anonymous(), httpService(support.startHttpBackend()));
    support.startGateway();

    final Logger logger = (Logger) LogManager.getLogger(GATEWAY_LOGGER);
    originalLevel = logger.getLevel();
    Configurator.setLevel(GATEWAY_LOGGER, Level.WARN);
    appender = new AbstractAppender("http2-cipher-capture", null, null, true, Property.EMPTY_ARRAY) {
      @Override
      public void append(LogEvent event) {
        if (event.getLevel() == Level.WARN) {
          warnings.add(event.getMessage().getFormattedMessage());
        }
      }
    };
    appender.start();
    logger.addAppender(appender);
    blockedCiphers = new GrpcGatewayTestSupport();
    blockedCiphers.getConfig().setIncludedSSLCiphers(Collections.singletonList(HTTP2_BLOCKED_CIPHER));
    blockedCiphers.startGateway();
  }

  @AfterClass
  public static void cleanupSuite() throws Exception {
    try {
      if (support != null) {
        support.close();
      }
      if (blockedCiphers != null) {
        blockedCiphers.close();
      }
    } finally {
      ((Logger) LogManager.getLogger(GATEWAY_LOGGER)).removeAppender(appender);
      appender.stop();
      Configurator.setLevel(GATEWAY_LOGGER, originalLevel);
    }
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testSameResultOverHttp2AndHttp1() throws Exception {
    final HttpResponse<String> h2 = get(HttpClient.Version.HTTP_2);
    final HttpResponse<String> h1 = get(HttpClient.Version.HTTP_1_1);

    assertEquals(HttpClient.Version.HTTP_2, h2.version());
    assertEquals(HttpClient.Version.HTTP_1_1, h1.version());
    assertEquals(h2.body(), 200, h2.statusCode());
    assertEquals(h1.body(), 200, h1.statusCode());
    assertEquals("hello", h1.body());
    assertEquals("hello", h2.body());
    assertTrue("backend did not receive both requests", support.httpBackend().isEmpty());
    // Customizers (e.g. the Server header setting) apply to both protocols alike.
    assertEquals(h1.headers().firstValue("server").isPresent(), h2.headers().firstValue("server").isPresent());
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testWarnsWhenNoCipherSuiteAllowsHttp2() {
    final String port = Integer.toString(blockedCiphers.gatewayPort());
    synchronized (warnings) {
      assertTrue("no HTTP/2 cipher warning for port " + port + " in " + warnings, warnings.stream()
          .anyMatch(message -> message.contains("INADEQUATE_SECURITY") && message.contains(port)));
      final String allowedPort = Integer.toString(support.gatewayPort());
      assertTrue("unexpected HTTP/2 cipher warning for port " + allowedPort, warnings.stream()
          .noneMatch(message -> message.contains("INADEQUATE_SECURITY") && message.contains(allowedPort)));
    }
  }

  /*
   * The backend only answers GET /hello carrying X-Forwarded-Host for the gateway's authority:
   * HTTP/2 has no Host header, so this checks the authority still reaches the backend.
   */
  private static HttpResponse<String> get(HttpClient.Version version) throws Exception {
    support.httpBackend().expect()
        .method("GET")
        .pathInfo("/hello")
        .header("X-Forwarded-Host", "localhost:" + support.gatewayPort())
        .respond()
        .status(200)
        .contentType("text/plain")
        .content("hello", StandardCharsets.UTF_8);
    // The trust-all X509ExtendedTrustManager also skips host name verification.
    final HttpClient client = HttpClient.newBuilder()
        .version(version)
        .sslContext(trustAllSslContext())
        .connectTimeout(Duration.ofSeconds(GrpcGatewayTestSupport.TIMEOUT_SECONDS))
        .build();
    final HttpRequest request = HttpRequest.newBuilder(
        URI.create("https://localhost:" + support.gatewayPort() + "/gateway/web/httptest/hello"))
        .timeout(Duration.ofSeconds(GrpcGatewayTestSupport.TIMEOUT_SECONDS))
        .GET()
        .build();
    return client.send(request, HttpResponse.BodyHandlers.ofString());
  }
}
