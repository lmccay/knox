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
import org.apache.knox.gateway.audit.api.Action;
import org.apache.knox.gateway.audit.api.ActionOutcome;
import org.apache.knox.gateway.audit.api.AuditContext;
import org.apache.knox.gateway.audit.api.AuditService;
import org.apache.knox.gateway.audit.api.AuditServiceFactory;
import org.apache.knox.gateway.audit.api.Auditor;
import org.apache.knox.gateway.audit.api.CorrelationContext;
import org.apache.knox.gateway.audit.api.CorrelationService;
import org.apache.knox.gateway.audit.api.CorrelationServiceFactory;
import org.apache.knox.gateway.audit.api.ResourceType;
import org.apache.knox.gateway.audit.log4j.audit.AuditConstants;
import org.apache.knox.gateway.i18n.resources.ResourcesFactory;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * State of one proxied gRPC call, from the dispatch filter until the async exchange completes.
 *
 * <p>The provider chain, the audit context and the correlation context all belong to the request
 * thread and are gone by the time the call ends, so this captures them on that thread. The proxy
 * handler records the final gRPC status here and runs its callbacks in the captured correlation
 * context; when the async exchange completes, {@link #finish()} writes the call's single final
 * ACCESS audit record.</p>
 */
class GrpcCallAudit {

  private static final GrpcDispatchResources RES = ResourcesFactory.get(GrpcDispatchResources.class);
  private static final AuditService AUDIT_SERVICE = AuditServiceFactory.getAuditService();
  private static final CorrelationService CORRELATION_SERVICE = CorrelationServiceFactory.getCorrelationService();
  private static final Auditor AUDITOR = AUDIT_SERVICE.getAuditor(
      AuditConstants.DEFAULT_AUDITOR_NAME, AuditConstants.KNOX_SERVICE_NAME, AuditConstants.KNOX_COMPONENT_NAME);

  /** For calls the filter does not track; records nothing and runs callbacks as they are. */
  static final GrpcCallAudit UNTRACKED = new GrpcCallAudit(null, null, null, null);

  private final String resource;
  private final AuditContext auditContext;
  private final CorrelationContext correlationContext;
  private final Runnable onFinish;
  private final long startNanos = System.nanoTime();
  private final AtomicReference<Status> status = new AtomicReference<>();
  private final AtomicBoolean finished = new AtomicBoolean();

  /**
   * @param resource the audited resource (the request's gateway URL)
   * @param auditContext the audit context of the request thread
   * @param correlationContext the correlation context of the request thread
   * @param onFinish run once when the call is finished, or null
   */
  GrpcCallAudit(String resource, AuditContext auditContext, CorrelationContext correlationContext,
                Runnable onFinish) {
    this.resource = resource;
    this.auditContext = auditContext;
    this.correlationContext = correlationContext;
    this.onFinish = onFinish;
  }

  /** Records the call's final status. The first status recorded wins. */
  void recordStatus(Status callStatus) {
    status.compareAndSet(null, callStatus);
  }

  Status status() {
    return status.get();
  }

  /** Runs the task with the request's correlation context attached to the current thread. */
  void runInContext(Runnable task) {
    if (correlationContext == null) {
      task.run();
      return;
    }
    final CorrelationContext previous = CORRELATION_SERVICE.getContext();
    CORRELATION_SERVICE.attachContext(correlationContext);
    try {
      task.run();
    } finally {
      CORRELATION_SERVICE.detachContext();
      if (previous != null) {
        CORRELATION_SERVICE.attachContext(previous);
      }
    }
  }

  /**
   * Writes the final ACCESS record once: SUCCESS for {@code OK}, otherwise FAILURE, with the gRPC
   * status and the call duration. A call that ended without a recorded status is a FAILURE.
   */
  void finish() {
    if (this == UNTRACKED || !finished.compareAndSet(false, true)) {
      return;
    }
    try {
      final Status callStatus = status.get();
      final long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
      final String outcome = callStatus != null && callStatus.isOk() ? ActionOutcome.SUCCESS : ActionOutcome.FAILURE;
      final String message = callStatus == null
          ? RES.callEndedWithoutStatus(millis)
          : RES.callStatus(callStatus.getCode().name(), describe(callStatus), millis);
      runInContext(() -> audit(outcome, message));
    } finally {
      if (onFinish != null) {
        onFinish.run();
      }
    }
  }

  /** Discards the call without auditing it; the gateway writes the usual record instead. */
  void discard() {
    if (finished.compareAndSet(false, true) && onFinish != null) {
      onFinish.run();
    }
  }

  private void audit(String outcome, String message) {
    final AuditContext previous = AUDIT_SERVICE.getContext();
    if (auditContext != null) {
      AUDIT_SERVICE.attachContext(auditContext);
    }
    try {
      AUDITOR.audit(Action.ACCESS, resource, ResourceType.URI, outcome, message);
    } finally {
      AUDIT_SERVICE.detachContext();
      if (previous != null) {
        AUDIT_SERVICE.attachContext(previous);
      }
    }
  }

  private static String describe(Status callStatus) {
    return callStatus.getDescription() == null ? "" : callStatus.getDescription();
  }
}
