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

import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.Status;
import org.apache.knox.gateway.i18n.messages.MessagesFactory;

import java.util.function.Function;

/**
 * Proxies one gRPC call to the backend: messages, half-close and cancellation flow from the client
 * to the backend; headers, messages and the final status with trailers flow back. Flow control
 * requests one message at a time in each direction so that backpressure carries end to end.
 */
final class ProxyCallHandler implements ServerCallHandler<byte[], byte[]> {

  private static final GrpcDispatchMessages LOG = MessagesFactory.get(GrpcDispatchMessages.class);
  private static final Metadata.Key<String> CALL_ID_KEY =
      Metadata.Key.of(GrpcDispatchFilter.CALL_ID_HEADER, Metadata.ASCII_STRING_MARSHALLER);

  private final Channel backend;
  private final MethodDescriptor<byte[], byte[]> method;
  private final Function<String, GrpcCallAudit> calls;

  ProxyCallHandler(Channel backend, MethodDescriptor<byte[], byte[]> method, Function<String, GrpcCallAudit> calls) {
    this.backend = backend;
    this.method = method;
    this.calls = calls;
  }

  @Override
  public ServerCall.Listener<byte[]> startCall(ServerCall<byte[], byte[]> serverCall, Metadata headers) {
    // Header policy (what reaches the backend) is applied by GrpcIdentityRequestWrapper before
    // the servlet adapter builds this metadata; only the internal call id is left to remove.
    final GrpcCallAudit call = calls.apply(headers.get(CALL_ID_KEY));
    headers.removeAll(CALL_ID_KEY);
    CallOptions options = CallOptions.DEFAULT;
    final Deadline deadline = Context.current().getDeadline();
    if (deadline != null) {
      options = options.withDeadline(deadline);
    }
    final ClientCall<byte[], byte[]> clientCall = backend.newCall(method, options);
    final CallProxy proxy = new CallProxy(serverCall, clientCall, call, method.getFullMethodName());
    proxy.run(() -> {
      LOG.proxyCallStarted(method.getFullMethodName());
      clientCall.start(proxy.backendListener, headers);
      serverCall.request(1);
      clientCall.request(1);
    });
    return proxy.clientListener;
  }

  /*
   * Joins the client-facing ServerCall and the backend ClientCall. A single lock serializes all
   * use of both calls, since the two listeners are invoked on different threads. Every callback
   * runs in the request's correlation context, so its log lines carry the request id.
   */
  private static final class CallProxy {
    private final Object lock = new Object();
    private final ServerCall<byte[], byte[]> serverCall;
    private final ClientCall<byte[], byte[]> clientCall;
    private final GrpcCallAudit call;
    private final String methodName;
    private boolean needToRequestFromClient;
    private boolean needToRequestFromBackend;

    CallProxy(ServerCall<byte[], byte[]> serverCall, ClientCall<byte[], byte[]> clientCall,
              GrpcCallAudit call, String methodName) {
      this.serverCall = serverCall;
      this.clientCall = clientCall;
      this.call = call;
      this.methodName = methodName;
    }

    void run(Runnable task) {
      call.runInContext(() -> {
        synchronized (lock) {
          task.run();
        }
      });
    }

    final ServerCall.Listener<byte[]> clientListener = new ServerCall.Listener<byte[]>() {
      @Override
      public void onMessage(byte[] message) {
        run(() -> {
          clientCall.sendMessage(message);
          if (clientCall.isReady()) {
            serverCall.request(1);
          } else {
            needToRequestFromClient = true;
          }
        });
      }

      @Override
      public void onHalfClose() {
        run(clientCall::halfClose);
      }

      @Override
      public void onCancel() {
        run(() -> {
          call.recordStatus(Status.CANCELLED.withDescription("Client cancelled the call"));
          LOG.proxyCallCancelledByClient(methodName);
          clientCall.cancel("Client cancelled the call", null);
        });
      }

      @Override
      public void onReady() {
        run(() -> {
          if (needToRequestFromBackend) {
            needToRequestFromBackend = false;
            clientCall.request(1);
          }
        });
      }
    };

    final ClientCall.Listener<byte[]> backendListener = new ClientCall.Listener<byte[]>() {
      @Override
      public void onHeaders(Metadata headers) {
        run(() -> serverCall.sendHeaders(headers));
      }

      @Override
      public void onMessage(byte[] message) {
        run(() -> {
          serverCall.sendMessage(message);
          if (serverCall.isReady()) {
            clientCall.request(1);
          } else {
            needToRequestFromBackend = true;
          }
        });
      }

      @Override
      public void onClose(Status status, Metadata trailers) {
        run(() -> {
          // Recorded before closing: closing completes the async exchange, which audits the call.
          call.recordStatus(status);
          LOG.proxyCallClosed(methodName, status.getCode().name());
          try {
            serverCall.close(status, trailers);
          } catch (IllegalStateException e) {
            // The client side already completed (for example it cancelled); nothing left to send.
          }
        });
      }

      @Override
      public void onReady() {
        run(() -> {
          if (needToRequestFromClient) {
            needToRequestFromClient = false;
            serverCall.request(1);
          }
        });
      }
    };
  }
}
