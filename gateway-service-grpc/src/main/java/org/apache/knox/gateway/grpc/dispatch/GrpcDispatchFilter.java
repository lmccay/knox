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
import io.grpc.servlet.jakarta.ServletAdapter;
import io.grpc.servlet.jakarta.ServletServerBuilder;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.knox.gateway.audit.api.AuditService;
import org.apache.knox.gateway.audit.api.AuditServiceFactory;
import org.apache.knox.gateway.audit.api.CorrelationService;
import org.apache.knox.gateway.audit.api.CorrelationServiceFactory;
import org.apache.knox.gateway.filter.AbstractGatewayFilter;
import org.apache.knox.gateway.grpc.GrpcConstants;
import org.apache.knox.gateway.i18n.messages.MessagesFactory;
import org.apache.knox.gateway.security.SubjectUtils;

import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;

/**
 * Terminal ("dispatch") filter of a gRPC service's resource chain. By the time a request reaches it,
 * the topology's providers have authenticated, asserted identity and authorized it. The request is
 * then handed to an embedded grpc-servlet {@link ServletAdapter} whose only handler proxies every
 * method to the backend server.
 */
public class GrpcDispatchFilter implements Filter {

  private static final GrpcDispatchMessages LOG = MessagesFactory.get(GrpcDispatchMessages.class);

  static final String IDENTITY_HEADER_PARAM = "grpc.identity.header";
  static final String FORWARD_AUTHORIZATION_PARAM = "grpc.forward.authorization";
  static final String DEFAULT_IDENTITY_HEADER = "x-knox-effective-user";
  /** Internal header linking the call to its {@link GrpcCallAudit}; removed before forwarding. */
  static final String CALL_ID_HEADER = "x-knox-grpc-call-id";
  /** Topology qualifier header (D3); used by the gateway for routing, never forwarded. */
  static final String TOPOLOGY_HEADER = "x-knox-topology";
  static final String EXECUTOR_THREADS_PARAM = "grpc.executor.threads";
  static final int DEFAULT_EXECUTOR_THREADS = Math.max(4, 2 * Runtime.getRuntime().availableProcessors());

  private static final AuditService AUDIT_SERVICE = AuditServiceFactory.getAuditService();
  private static final CorrelationService CORRELATION_SERVICE = CorrelationServiceFactory.getCorrelationService();

  private static final long CHANNEL_SHUTDOWN_SECONDS = 5;
  private static final int MAX_EXECUTOR_THREADS = 1024;

  private String backendUrl;
  private String routePrefix;
  private String identityHeader;
  private Set<String> removedHeaders;
  private ManagedChannel channel;
  private ServletAdapter adapter;
  private ThreadPoolExecutor executor;
  private final Map<String, GrpcCallAudit> calls = new ConcurrentHashMap<>();

  @Override
  public void init(FilterConfig filterConfig) throws ServletException {
    backendUrl = filterConfig.getInitParameter(GrpcConstants.BACKEND_URL_PARAM);
    routePrefix = filterConfig.getInitParameter(GrpcConstants.ROUTE_PREFIX_PARAM);
    final String header = filterConfig.getInitParameter(IDENTITY_HEADER_PARAM);
    identityHeader = (header == null || header.trim().isEmpty() ? DEFAULT_IDENTITY_HEADER : header.trim())
        .toLowerCase(Locale.ROOT);

    removedHeaders = new HashSet<>();
    removedHeaders.add("cookie");
    removedHeaders.add(TOPOLOGY_HEADER);
    if (!Boolean.parseBoolean(filterConfig.getInitParameter(FORWARD_AUTHORIZATION_PARAM))) {
      removedHeaders.add("authorization");
    }

    executor = createExecutor(filterConfig);
    try {
      channel = GrpcChannelFactory.create(filterConfig, backendUrl, executor);
    } catch (ServletException e) {
      LOG.invalidBackendConfiguration(backendUrl, e);
      executor.shutdownNow();
      throw e;
    }
    adapter = new ServletServerBuilder()
        .fallbackHandlerRegistry(new ProxyHandlerRegistry(channel, this::callFor))
        .methodNameResolver(this::resolveMethodName)
        .maxInboundMessageSize(GrpcChannelFactory.maxInboundMessageSize(filterConfig))
        .executor(executor)
        .buildServletAdapter();
    LOG.dispatchInitialized(backendUrl, routePrefix);
  }

  /*
   * The routing handler records the original method path ("package.Service/Method") as a request
   * attribute. Requests that addressed /{gateway}/{topology}{prefix}/package.Service/Method directly
   * have no attribute, so fall back to the path info after the route prefix.
   */
  private String resolveMethodName(HttpServletRequest request) {
    final Object method = request.getAttribute(GrpcConstants.METHOD_ATTRIBUTE);
    if (method instanceof String) {
      return (String) method;
    }
    String path = request.getPathInfo() == null ? "" : request.getPathInfo();
    if (routePrefix != null && path.startsWith(routePrefix + "/")) {
      path = path.substring(routePrefix.length());
    }
    return path.startsWith("/") ? path.substring(1) : path;
  }

  @Override
  public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
      throws IOException, ServletException {
    final HttpServletRequest httpRequest = (HttpServletRequest) request;
    final HttpServletResponse httpResponse = (HttpServletResponse) response;
    if (!ServletAdapter.isGrpc(httpRequest)) {
      LOG.rejectingNonGrpcRequest(httpRequest.getContentType());
      httpResponse.sendError(HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE);
      return;
    }
    // Read the asserted identity, audit and correlation contexts here: gRPC handlers run on other
    // threads, where the Subject and contexts established by the provider chain are not available.
    final String identity = SubjectUtils.getCurrentEffectivePrincipalName();
    final String callId = UUID.randomUUID().toString();
    final GrpcCallAudit call = new GrpcCallAudit(
        (String) httpRequest.getAttribute(AbstractGatewayFilter.SOURCE_REQUEST_CONTEXT_URL_ATTRIBUTE_NAME),
        AUDIT_SERVICE.getContext(), CORRELATION_SERVICE.getContext(), () -> calls.remove(callId));
    calls.put(callId, call);

    final Map<String, String> added = new HashMap<>();
    added.put(identityHeader, identity);
    added.put(CALL_ID_HEADER, callId);
    // The outcome is known only when the call ends; GrpcCallLifecycleListener audits it then.
    httpRequest.setAttribute(AbstractGatewayFilter.AUDIT_DEFERRED_ATTRIBUTE_NAME, Boolean.TRUE);
    boolean tracked = false;
    try {
      adapter.doPost(new GrpcIdentityRequestWrapper(httpRequest, added, removedHeaders), httpResponse);
      if (httpRequest.isAsyncStarted()) {
        httpRequest.getAsyncContext().addListener(new GrpcCallLifecycleListener(call));
        tracked = true;
      }
    } finally {
      if (!tracked) {
        // Rejected before the call started: the gateway audits the response as usual.
        httpRequest.removeAttribute(AbstractGatewayFilter.AUDIT_DEFERRED_ATTRIBUTE_NAME);
        call.discard();
      }
    }
  }

  /** The call with the given id, or {@link GrpcCallAudit#UNTRACKED} if it is unknown. */
  private GrpcCallAudit callFor(String callId) {
    final GrpcCallAudit call = callId == null ? null : calls.get(callId);
    return call == null ? GrpcCallAudit.UNTRACKED : call;
  }

  /*
   * One bounded pool per service runs the adapter's and the backend channel's callbacks. The
   * callbacks only move messages between the two calls and never block, so a fixed number of
   * threads serves any number of calls; work queues when all threads are busy.
   */
  private ThreadPoolExecutor createExecutor(FilterConfig filterConfig) throws ServletException {
    final long configured = GrpcChannelFactory.longParam(filterConfig, EXECUTOR_THREADS_PARAM);
    if (configured > MAX_EXECUTOR_THREADS) {
      throw new ServletException(EXECUTOR_THREADS_PARAM + " is too large: " + configured);
    }
    final int threads = configured > 0 ? (int) configured : DEFAULT_EXECUTOR_THREADS;
    final String namePrefix = "knox-grpc" + (routePrefix == null ? "" : routePrefix.replace('/', '-')) + "-";
    final AtomicInteger count = new AtomicInteger();
    final ThreadPoolExecutor pool = new ThreadPoolExecutor(threads, threads, 60L, TimeUnit.SECONDS,
        new LinkedBlockingQueue<>(), runnable -> {
          final Thread thread = new Thread(runnable, namePrefix + count.incrementAndGet());
          thread.setDaemon(true);
          return thread;
        });
    pool.allowCoreThreadTimeOut(true);
    return pool;
  }

  @Override
  public void destroy() {
    if (adapter != null) {
      adapter.destroy();
    }
    if (channel != null) {
      channel.shutdown();
      try {
        if (!channel.awaitTermination(CHANNEL_SHUTDOWN_SECONDS, TimeUnit.SECONDS)) {
          channel.shutdownNow();
        }
      } catch (InterruptedException e) {
        LOG.channelShutdownInterrupted(backendUrl);
        channel.shutdownNow();
        Thread.currentThread().interrupt();
      }
    }
    if (executor != null) {
      executor.shutdown();
    }
  }
}
