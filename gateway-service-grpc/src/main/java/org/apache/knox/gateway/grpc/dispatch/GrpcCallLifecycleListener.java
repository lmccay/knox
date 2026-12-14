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
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;

/**
 * Ends a {@link GrpcCallAudit} when the gRPC call's async exchange completes. The container calls
 * {@code onComplete} after {@code onTimeout} and {@code onError} as well, so those only record a
 * fallback status for calls the proxy did not close itself.
 */
class GrpcCallLifecycleListener implements AsyncListener {

  private final GrpcCallAudit call;

  GrpcCallLifecycleListener(GrpcCallAudit call) {
    this.call = call;
  }

  @Override
  public void onComplete(AsyncEvent event) {
    call.finish();
  }

  @Override
  public void onTimeout(AsyncEvent event) {
    call.recordStatus(Status.DEADLINE_EXCEEDED.withDescription("Async request timed out"));
  }

  @Override
  public void onError(AsyncEvent event) {
    final Throwable cause = event.getThrowable();
    call.recordStatus(Status.CANCELLED.withDescription("Exchange failed: " + (cause == null ? "unknown" : cause)));
  }

  @Override
  public void onStartAsync(AsyncEvent event) {
    // Re-register for a new async cycle, should the request be dispatched again.
    event.getAsyncContext().addListener(this);
  }
}
