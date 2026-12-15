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

import io.grpc.Status;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import org.apache.knox.gateway.audit.api.Action;
import org.apache.knox.gateway.audit.api.ActionOutcome;
import org.apache.knox.gateway.audit.api.CorrelationService;
import org.apache.knox.gateway.audit.api.CorrelationServiceFactory;
import org.apache.knox.gateway.audit.log4j.audit.AuditConstants;
import org.apache.knox.gateway.audit.log4j.audit.Log4jAuditContext;
import org.apache.knox.gateway.audit.log4j.correlation.Log4jCorrelationContext;
import org.apache.knox.test.log.CollectAppender;
import org.apache.logging.log4j.core.LogEvent;
import org.easymock.EasyMock;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The final audit record of a call, and the async listener that triggers it. */
public class GrpcCallAuditTest {

  private static final CorrelationService CORRELATION = CorrelationServiceFactory.getCorrelationService();

  private final AtomicInteger finished = new AtomicInteger();

  @Before
  public void setUp() {
    CollectAppender.queue.clear();
    CORRELATION.detachContext();
  }

  @After
  public void tearDown() {
    CORRELATION.detachContext();
  }

  @Test
  public void testOkIsAuditedOnceAsSuccessWithRequestContexts() {
    final GrpcCallAudit call = newCall();
    call.recordStatus(Status.OK);
    call.recordStatus(Status.INTERNAL);
    call.finish();
    call.finish();
    assertEquals(1, CollectAppender.queue.size());
    final LogEvent record = CollectAppender.queue.iterator().next();
    assertEquals(Action.ACCESS, record.getContextData().getValue(AuditConstants.MDC_ACTION_KEY));
    assertEquals("/gateway/t/svc/a.B/C", record.getContextData().getValue(AuditConstants.MDC_RESOURCE_NAME_KEY));
    assertEquals(ActionOutcome.SUCCESS, record.getContextData().getValue(AuditConstants.MDC_OUTCOME_KEY));
    assertTrue(record.getMessage().getFormattedMessage(),
        record.getMessage().getFormattedMessage().matches("gRPC status: OK \\(\\), duration: \\d+ ms"));
    assertEquals("alice", Log4jAuditContext.of(record).getUsername());
    assertEquals("req-1", Log4jCorrelationContext.of(record).getRequestId());
    assertEquals(1, finished.get());
  }

  @Test
  public void testErrorStatusIsFailureWithDescription() {
    final GrpcCallAudit call = newCall();
    call.recordStatus(Status.NOT_FOUND.withDescription("no such thing"));
    call.finish();
    final LogEvent record = CollectAppender.queue.iterator().next();
    assertEquals(ActionOutcome.FAILURE, record.getContextData().getValue(AuditConstants.MDC_OUTCOME_KEY));
    assertTrue(record.getMessage().getFormattedMessage().startsWith("gRPC status: NOT_FOUND (no such thing), "));
  }

  @Test
  public void testCallWithoutStatusIsFailure() {
    newCall().finish();
    final LogEvent record = CollectAppender.queue.iterator().next();
    assertEquals(ActionOutcome.FAILURE, record.getContextData().getValue(AuditConstants.MDC_OUTCOME_KEY));
    assertTrue(record.getMessage().getFormattedMessage().startsWith("gRPC call ended without a status"));
  }

  @Test
  public void testListenerTimeoutRecordsDeadlineExceededThenCompleteAudits() {
    final GrpcCallAudit call = newCall();
    final GrpcCallLifecycleListener listener = new GrpcCallLifecycleListener(call);
    listener.onTimeout(event(null));
    assertTrue(CollectAppender.queue.isEmpty());
    listener.onComplete(event(null));
    assertEquals(Status.Code.DEADLINE_EXCEEDED, call.status().getCode());
    assertEquals(1, CollectAppender.queue.size());
    assertEquals(ActionOutcome.FAILURE,
        CollectAppender.queue.iterator().next().getContextData().getValue(AuditConstants.MDC_OUTCOME_KEY));
  }

  @Test
  public void testStatusRecordedByProxyWinsOverListenerFallback() {
    final GrpcCallAudit call = newCall();
    final GrpcCallLifecycleListener listener = new GrpcCallLifecycleListener(call);
    call.recordStatus(Status.OK);
    listener.onError(event(new IllegalStateException("reset")));
    listener.onComplete(event(null));
    assertEquals(ActionOutcome.SUCCESS,
        CollectAppender.queue.iterator().next().getContextData().getValue(AuditConstants.MDC_OUTCOME_KEY));
  }

  @Test
  public void testListenerErrorRecordsCancelled() {
    final GrpcCallAudit call = newCall();
    new GrpcCallLifecycleListener(call).onError(event(new IllegalStateException("reset")));
    assertEquals(Status.Code.CANCELLED, call.status().getCode());
    assertTrue(call.status().getDescription().contains("reset"));
  }

  @Test
  public void testDiscardWritesNothing() {
    final GrpcCallAudit call = newCall();
    call.discard();
    call.finish();
    assertTrue(CollectAppender.queue.isEmpty());
    assertEquals(1, finished.get());
  }

  @Test
  public void testUntrackedWritesNothing() {
    GrpcCallAudit.UNTRACKED.recordStatus(Status.OK);
    GrpcCallAudit.UNTRACKED.finish();
    assertTrue(CollectAppender.queue.isEmpty());
  }

  @Test
  public void testRunInContextAttachesAndRestoresCorrelation() {
    final GrpcCallAudit call = newCall();
    final String[] seen = new String[1];
    call.runInContext(() -> seen[0] = CORRELATION.getContext().getRequestId());
    assertEquals("req-1", seen[0]);
    assertNull(CORRELATION.getContext());

    CORRELATION.attachContext(new Log4jCorrelationContext("outer", null, null));
    call.runInContext(() -> seen[0] = CORRELATION.getContext().getRequestId());
    assertEquals("req-1", seen[0]);
    assertEquals("outer", CORRELATION.getContext().getRequestId());
  }

  private static AsyncEvent event(Throwable error) {
    final AsyncContext context = EasyMock.createNiceMock(AsyncContext.class);
    EasyMock.replay(context);
    return new AsyncEvent(context, error);
  }

  private GrpcCallAudit newCall() {
    final Log4jAuditContext audit = new Log4jAuditContext("alice", null, null, "GRPC", "10.0.0.1", "client");
    return new GrpcCallAudit("/gateway/t/svc/a.B/C", audit, new Log4jCorrelationContext("req-1", null, null),
        finished::incrementAndGet);
  }
}
