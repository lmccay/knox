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
import io.grpc.ClientCall;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import org.apache.knox.gateway.audit.api.Action;
import org.apache.knox.gateway.audit.api.ActionOutcome;
import org.apache.knox.gateway.audit.log4j.audit.AuditConstants;
import org.apache.knox.gateway.audit.log4j.audit.Log4jAuditContext;
import org.apache.knox.gateway.audit.log4j.correlation.Log4jCorrelationContext;
import org.apache.knox.test.TestUtils;
import org.apache.knox.test.log.CollectAppender;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.apache.knox.gateway.GrpcGatewayTestSupport.TIMEOUT_SECONDS;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.acls;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.assertStatus;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.basic;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.findFreePort;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.grpcService;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.method;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.shiro;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.unary;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * M13: each gRPC call gets Knox's request-start ACCESS record and exactly one final record written
 * when the call ends, carrying the gRPC outcome, the user and the request's correlation id. Log
 * lines from the proxy's gRPC threads carry the same correlation id.
 */
public class GatewayGrpcAuditFuncTest {

  private static final String GRPC_LOGGER = "org.apache.knox.gateway.grpc";

  private static final List<LogEvent> proxyEvents = Collections.synchronizedList(new ArrayList<>());
  private static GrpcGatewayTestSupport support;
  private static Channel hdfs;
  private static AbstractAppender appender;
  private static Level originalLevel;

  @BeforeClass
  public static void setupSuite() throws Exception {
    support = new GrpcGatewayTestSupport("m13.Echo");
    final String providers = shiro(support.ldapUrl()) + acls("hdfs;*;*");
    support.writeTopology("m13", providers, grpcService(support.backendUrl(), "m13.Echo"));
    support.writeTopology("m13u", providers, grpcService("grpc://localhost:" + findFreePort(), "m13u.Echo"));
    support.startGateway();
    hdfs = basic(support.channel(support.gatewayPort()), "hdfs", "hdfs-password");

    final Logger logger = (Logger) LogManager.getLogger(GRPC_LOGGER);
    originalLevel = logger.getLevel();
    Configurator.setLevel(GRPC_LOGGER, Level.DEBUG);
    appender = new AbstractAppender("grpc-proxy-capture", null, null, true, Property.EMPTY_ARRAY) {
      @Override
      public void append(LogEvent event) {
        proxyEvents.add(event.toImmutable());
      }
    };
    appender.start();
    logger.addAppender(appender);
  }

  @AfterClass
  public static void cleanupSuite() throws Exception {
    CollectAppender.queue.clear();
    try {
      if (support != null) {
        support.close();
      }
    } finally {
      ((Logger) LogManager.getLogger(GRPC_LOGGER)).removeAppender(appender);
      appender.stop();
      Configurator.setLevel(GRPC_LOGGER, originalLevel);
    }
  }

  @Before
  public void clearAudit() {
    CollectAppender.queue.clear();
    proxyEvents.clear();
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM13SuccessfulCallAudit() throws Exception {
    unary(hdfs, "m13.Echo", "hello");
    final String requestId = assertFinalAccessRecord("/gateway/m13/grpctest/m13.Echo/Unary",
        ActionOutcome.SUCCESS, Status.Code.OK);
    assertProxyLogCarries(requestId, "m13.Echo/Unary");
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM13BackendErrorAuditedAsFailure() throws Exception {
    assertStatus(Status.Code.NOT_FOUND, () -> unary(hdfs, "m13.Echo", "Fail", "thing"));
    assertFinalAccessRecord("/gateway/m13/grpctest/m13.Echo/Fail", ActionOutcome.FAILURE, Status.Code.NOT_FOUND);
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM13UnreachableBackendAuditedAsFailure() throws Exception {
    assertStatus(Status.Code.UNAVAILABLE, () -> unary(hdfs, "m13u.Echo", "hello"));
    assertFinalAccessRecord("/gateway/m13u/grpctest/m13u.Echo/Unary", ActionOutcome.FAILURE, Status.Code.UNAVAILABLE);
  }

  /* The final record is written when the call ends, not when the filter chain returns. */
  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM13AuditedWhenCallCompletes() throws Exception {
    final String path = "/gateway/m13/grpctest/m13.Echo/Bidi";
    final BidiCall call = new BidiCall(hdfs);
    call.send("a");
    assertEquals("bidi:a", call.received.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    awaitAccessRecords(path, 1);
    TimeUnit.MILLISECONDS.sleep(500);
    assertEquals("final record written while the call is open", 1, accessRecords(path).size());
    call.halfClose();
    assertTrue(call.closed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    assertEquals(Status.Code.OK, call.status.get().getCode());
    assertFinalAccessRecord(path, ActionOutcome.SUCCESS, Status.Code.OK);
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM13ClientCancelAuditedAsFailure() throws Exception {
    final String path = "/gateway/m13/grpctest/m13.Echo/Bidi";
    final BidiCall call = new BidiCall(hdfs);
    call.send("a");
    assertEquals("bidi:a", call.received.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    call.call.cancel("test cancels", null);
    assertFinalAccessRecord(path, ActionOutcome.FAILURE, Status.Code.CANCELLED);
  }

  /*
   * Asserts the request-start record (outcome "unavailable") and one final record with the given
   * outcome and gRPC status, for the user, with the start record's correlation id. Returns that id.
   */
  private static String assertFinalAccessRecord(String path, String outcome, Status.Code code)
      throws InterruptedException {
    final List<LogEvent> records = awaitAccessRecords(path, 2);
    // Give a duplicate final record a chance to show up.
    TimeUnit.MILLISECONDS.sleep(200);
    assertEquals("access records for " + path, 2, accessRecords(path).size());
    final LogEvent start = records.get(0);
    final LogEvent end = records.get(1);
    assertEquals(ActionOutcome.UNAVAILABLE, start.getContextData().getValue(AuditConstants.MDC_OUTCOME_KEY));
    assertEquals(outcome, end.getContextData().getValue(AuditConstants.MDC_OUTCOME_KEY));
    final String message = end.getMessage().getFormattedMessage();
    assertTrue(message, message.startsWith("gRPC status: " + code.name() + " ("));
    assertTrue(message, message.matches(".*, duration: \\d+ ms"));
    assertEquals("hdfs", Log4jAuditContext.of(end).getUsername());
    final String requestId = Log4jCorrelationContext.of(end).getRequestId();
    assertNotNull("no correlation id on the access record", requestId);
    assertEquals(Log4jCorrelationContext.of(start).getRequestId(), requestId);
    return requestId;
  }

  private static void assertProxyLogCarries(String requestId, String methodName) {
    synchronized (proxyEvents) {
      final List<String> messages = proxyEvents.stream()
          .filter(event -> event.getMessage().getFormattedMessage().contains(methodName))
          .map(event -> Log4jCorrelationContext.of(event).getRequestId() + " " + event.getMessage().getFormattedMessage())
          .collect(Collectors.toList());
      assertTrue("no proxy log lines for " + methodName, messages.size() >= 2);
      assertTrue("proxy callbacks not on the service's executor", proxyEvents.stream()
          .filter(event -> event.getMessage().getFormattedMessage().contains(methodName))
          .allMatch(event -> event.getThreadName().startsWith("knox-grpc-grpctest-")));
      assertTrue(messages.toString(), messages.stream().allMatch(message -> message.startsWith(requestId + " ")));
    }
  }

  private static List<LogEvent> awaitAccessRecords(String path, int count) throws InterruptedException {
    final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
    List<LogEvent> records = accessRecords(path);
    while (records.size() < count && System.nanoTime() < deadline) {
      TimeUnit.MILLISECONDS.sleep(50);
      records = accessRecords(path);
    }
    assertEquals("access records for " + path + ": " + records, count, records.size());
    return records;
  }

  private static List<LogEvent> accessRecords(String path) {
    return CollectAppender.queue.stream()
        .filter(event -> Action.ACCESS.equals(event.getContextData().getValue(AuditConstants.MDC_ACTION_KEY)))
        .filter(event -> {
          final String resource = event.getContextData().getValue(AuditConstants.MDC_RESOURCE_NAME_KEY);
          return resource != null && resource.endsWith(path);
        })
        .collect(Collectors.toList());
  }

  /* A raw bidi call, so the test controls half-close and cancellation. */
  private static final class BidiCall {
    final ClientCall<String, String> call;
    final BlockingQueue<String> received = new LinkedBlockingQueue<>();
    final AtomicReference<Status> status = new AtomicReference<>();
    final CountDownLatch closed = new CountDownLatch(1);

    BidiCall(Channel channel) {
      call = channel.newCall(method("m13.Echo", "Bidi", MethodDescriptor.MethodType.BIDI_STREAMING),
          CallOptions.DEFAULT.withDeadlineAfter(TIMEOUT_SECONDS, TimeUnit.SECONDS));
      call.start(new ClientCall.Listener<String>() {
        @Override
        public void onMessage(String message) {
          received.add(message);
          call.request(1);
        }

        @Override
        public void onClose(Status callStatus, Metadata trailers) {
          status.set(callStatus);
          closed.countDown();
        }
      }, new Metadata());
      call.request(1);
    }

    void send(String message) {
      call.sendMessage(message);
    }

    void halfClose() {
      call.halfClose();
    }
  }
}
