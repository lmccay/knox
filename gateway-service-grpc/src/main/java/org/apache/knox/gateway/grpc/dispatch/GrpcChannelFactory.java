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
package org.apache.knox.gateway.grpc.dispatch;

import io.grpc.ManagedChannel;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletException;
import org.apache.knox.gateway.config.GatewayConfig;
import org.apache.knox.gateway.services.GatewayServices;
import org.apache.knox.gateway.services.ServiceType;
import org.apache.knox.gateway.services.security.AliasService;
import org.apache.knox.gateway.services.security.KeystoreService;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.KeyStore;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * Builds the backend channel of a gRPC service from its filter params.
 *
 * <p>{@code grpc://} and {@code http://} URLs are plaintext; {@code grpcs://} and {@code https://}
 * use TLS with the same trust and client identity rules as the HTTP dispatch
 * ({@code DefaultHttpClientFactory#createSSLContext}): the gateway's HTTP client truststore when
 * configured, otherwise the JVM default trust; with two-way TLS ({@code useTwoWaySsl} or
 * gateway-wide two-way TLS) the gateway identity, or the dedicated client identity in single-EKU
 * mode, with the identity keystore as trust when no truststore is configured.</p>
 */
final class GrpcChannelFactory {

  static final String USE_TWO_WAY_SSL_PARAM = "useTwoWaySsl";
  static final String KEEPALIVE_TIME_PARAM = "grpc.keepalive.time";
  static final String KEEPALIVE_TIMEOUT_PARAM = "grpc.keepalive.timeout";
  static final String IDLE_TIMEOUT_PARAM = "grpc.idle.timeout";
  static final String MAX_INBOUND_MESSAGE_SIZE_PARAM = "grpc.max.inbound.message.size";

  /** The gRPC default. */
  static final int DEFAULT_MAX_INBOUND_MESSAGE_SIZE = 4 * 1024 * 1024;

  private GrpcChannelFactory() {
  }

  static ManagedChannel create(FilterConfig filterConfig, String url, Executor executor) throws ServletException {
    if (url == null) {
      throw new ServletException("No gRPC backend URL configured; set the service <url> in the topology");
    }
    final URI uri;
    try {
      uri = new URI(url);
    } catch (URISyntaxException e) {
      throw new ServletException("Invalid gRPC backend URL: " + url, e);
    }
    final String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
    final boolean tls = "grpcs".equals(scheme) || "https".equals(scheme);
    if (!tls && !"grpc".equals(scheme) && !"http".equals(scheme) || uri.getHost() == null || uri.getPort() < 0) {
      throw new ServletException("gRPC backend URL must be grpc[s]://host:port or http[s]://host:port: " + url);
    }

    final NettyChannelBuilder builder = NettyChannelBuilder.forAddress(uri.getHost(), uri.getPort())
        .executor(executor)
        .maxInboundMessageSize(maxInboundMessageSize(filterConfig));
    if (tls) {
      builder.sslContext(sslContext(filterConfig));
    } else {
      builder.usePlaintext();
    }
    final long keepAliveTime = millisParam(filterConfig, KEEPALIVE_TIME_PARAM);
    if (keepAliveTime > 0) {
      builder.keepAliveTime(keepAliveTime, TimeUnit.MILLISECONDS);
    }
    final long keepAliveTimeout = millisParam(filterConfig, KEEPALIVE_TIMEOUT_PARAM);
    if (keepAliveTimeout > 0) {
      builder.keepAliveTimeout(keepAliveTimeout, TimeUnit.MILLISECONDS);
    }
    final long idleTimeout = millisParam(filterConfig, IDLE_TIMEOUT_PARAM);
    if (idleTimeout > 0) {
      builder.idleTimeout(idleTimeout, TimeUnit.MILLISECONDS);
    }
    return builder.build();
  }

  static int maxInboundMessageSize(FilterConfig filterConfig) throws ServletException {
    final long size = longParam(filterConfig, MAX_INBOUND_MESSAGE_SIZE_PARAM);
    if (size > Integer.MAX_VALUE) {
      throw new ServletException(MAX_INBOUND_MESSAGE_SIZE_PARAM + " is too large: " + size);
    }
    return size > 0 ? (int) size : DEFAULT_MAX_INBOUND_MESSAGE_SIZE;
  }

  private static io.grpc.netty.shaded.io.netty.handler.ssl.SslContext sslContext(FilterConfig filterConfig)
      throws ServletException {
    final GatewayServices services = (GatewayServices) filterConfig.getServletContext()
        .getAttribute(GatewayServices.GATEWAY_SERVICES_ATTRIBUTE);
    final GatewayConfig gatewayConfig = (GatewayConfig) filterConfig.getServletContext()
        .getAttribute(GatewayConfig.GATEWAY_CONFIG_ATTRIBUTE);
    try {
      final SslContextBuilder builder = GrpcSslContexts.forClient();
      if (services != null) {
        final KeystoreService keystores = services.getService(ServiceType.KEYSTORE_SERVICE);
        final boolean singleEku = gatewayConfig != null && gatewayConfig.isSingleEkuEnabled();
        final boolean twoWaySsl = Boolean.parseBoolean(filterConfig.getInitParameter(USE_TWO_WAY_SSL_PARAM))
            || gatewayConfig != null && gatewayConfig.isHttpClientTwoWaySslEnabled();
        KeyStore trust = keystores.getTruststoreForHttpClient();
        if (twoWaySsl) {
          final AliasService aliases = services.getService(ServiceType.ALIAS_SERVICE);
          final KeyStore identity = singleEku ? keystores.getKeystoreForHttpClient() : keystores.getKeystoreForGateway();
          final char[] passphrase = singleEku ? aliases.getHttpClientKeyPassphrase() : aliases.getGatewayIdentityPassphrase();
          final KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
          keyManagers.init(identity, passphrase);
          builder.keyManager(keyManagers);
          if (trust == null) {
            trust = identity;
          }
        }
        if (trust != null) {
          final TrustManagerFactory trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
          trustManagers.init(trust);
          builder.trustManager(trustManagers);
        }
      }
      return builder.build();
    } catch (Exception e) {
      throw new ServletException("Unable to create the TLS context for the gRPC backend", e);
    }
  }

  static long millisParam(FilterConfig filterConfig, String name) throws ServletException {
    return longParam(filterConfig, name);
  }

  static long longParam(FilterConfig filterConfig, String name) throws ServletException {
    final String value = filterConfig.getInitParameter(name);
    if (value == null || value.trim().isEmpty()) {
      return 0;
    }
    try {
      return Long.parseLong(value.trim());
    } catch (NumberFormatException e) {
      throw new ServletException("Invalid value for " + name + ": " + value, e);
    }
  }
}
