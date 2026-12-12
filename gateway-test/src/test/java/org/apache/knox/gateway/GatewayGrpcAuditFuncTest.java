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
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.StreamObserver;
import org.apache.knox.gateway.audit.api.Action;
import org.apache.knox.gateway.audit.api.ActionOutcome;
import org.apache.knox.gateway.audit.log4j.audit.AuditConstants;
import org.apache.knox.gateway.audit.log4j.audit.Log4jAuditContext;
import org.apache.knox.gateway.audit.log4j.correlation.Log4jCorrelationContext;
import org.apache.knox.test.TestUtils;
import org.apache.knox.test.log.CollectAppender;
import org.apache.logging.log4j.core.LogEvent;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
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
 * KNOX-3402 matrix M13 (baseline): what the audit log records for gRPC calls through M4 (Shiro +
 * AclsAuthz). These tests record current behavior, not the desired behavior: Phase 2 must audit
 * the final gRPC outcome when the call completes. {@code GatewayFilter} audits the ACCESS record in its {@code finally} block with the
 * HTTP status at that moment; with async dispatch that is before the call completes, and gRPC
 * errors are carried in trailers, not the HTTP status.
 */
public class GatewayGrpcAuditFuncTest {

  private static GrpcGatewayTestSupport support;
  private static Channel hdfs;

  @BeforeClass
  public static void setupSuite() throws Exception {
    support = new GrpcGatewayTestSupport("m13.Echo");
    final String providers = shiro(support.ldapUrl()) + acls("hdfs;*;*");
    support.writeTopology("m13", providers, grpcService(support.backendUrl(), "m13.Echo"));
    support.writeTopology("m13u", providers, grpcService("grpc://localhost:" + findFreePort(), "m13u.Echo"));
    support.startGateway();
    hdfs = basic(support.channel(support.gatewayPort()), "hdfs", "hdfs-password");
  }

  @AfterClass
  public static void cleanupSuite() throws Exception {
    CollectAppender.queue.clear();
    if (support != null) {
      support.close();
    }
  }

  @Before
  public void clearAudit() {
    CollectAppender.queue.clear();
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM13SuccessfulCallAudit() throws Exception {
    unary(hdfs, "m13.Echo", "hello");
    assertFinalAccessRecordIsSuccess200("/gateway/m13/grpctest/m13.Echo/Unary");
  }

  /* Baseline: the backend's NOT_FOUND is not reflected in the audit log. */
  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM13BackendErrorAuditedAsSuccess() throws Exception {
    assertStatus(Status.Code.NOT_FOUND, () -> unary(hdfs, "m13.Echo", "Fail", "thing"));
    assertFinalAccessRecordIsSuccess200("/gateway/m13/grpctest/m13.Echo/Fail");
  }

  /* Baseline: an unreachable backend (UNAVAILABLE) is not reflected in the audit log. */
  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM13UnreachableBackendAuditedAsSuccess() throws Exception {
    assertStatus(Status.Code.UNAVAILABLE, () -> unary(hdfs, "m13u.Echo", "hello"));
    assertFinalAccessRecordIsSuccess200("/gateway/m13u/grpctest/m13u.Echo/Unary");
  }

  /* Baseline: the final access record is written while the call is still open. */
  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM13AuditedBeforeCallCompletes() throws Exception {
    final BlockingQueue<String> received = new LinkedBlockingQueue<>();
    final CountDownLatch done = new CountDownLatch(1);
    final StreamObserver<String> requests = ClientCalls.asyncBidiStreamingCall(
        hdfs.newCall(method("m13.Echo", "Bidi", MethodDescriptor.MethodType.BIDI_STREAMING),
            CallOptions.DEFAULT.withDeadlineAfter(TIMEOUT_SECONDS, TimeUnit.SECONDS)),
        new StreamObserver<String>() {
          @Override
          public void onNext(String value) {
            received.add(value);
          }

          @Override
          public void onError(Throwable t) {
            done.countDown();
          }

          @Override
          public void onCompleted() {
            done.countDown();
          }
        });
    requests.onNext("a");
    assertEquals("bidi:a", received.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    assertFinalAccessRecordIsSuccess200("/gateway/m13/grpctest/m13.Echo/Bidi");
    assertEquals("call completed before the audit check", 1, done.getCount());
    requests.onCompleted();
    assertTrue(done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
  }

  /*
   * Every request gets Knox's request-start ACCESS record (outcome "unavailable", i.e. not yet
   * known) and a final one. Asserts the final record is success / HTTP 200 for the user, with the
   * same correlation id as the start record.
   */
  private static void assertFinalAccessRecordIsSuccess200(String path) throws InterruptedException {
    final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
    List<LogEvent> records = accessRecords(path);
    while (records.size() < 2 && System.nanoTime() < deadline) {
      TimeUnit.MILLISECONDS.sleep(50);
      records = accessRecords(path);
    }
    assertEquals("access records for " + path, 2, records.size());
    final LogEvent start = records.get(0);
    final LogEvent end = records.get(1);
    assertEquals(ActionOutcome.UNAVAILABLE, start.getContextData().getValue(AuditConstants.MDC_OUTCOME_KEY));
    assertEquals(ActionOutcome.SUCCESS, end.getContextData().getValue(AuditConstants.MDC_OUTCOME_KEY));
    assertEquals("Response status: 200", end.getMessage().getFormattedMessage());
    assertEquals("hdfs", Log4jAuditContext.of(end).getUsername());
    final String requestId = Log4jCorrelationContext.of(end).getRequestId();
    assertNotNull("no correlation id on the access record", requestId);
    assertEquals(Log4jCorrelationContext.of(start).getRequestId(), requestId);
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
}
