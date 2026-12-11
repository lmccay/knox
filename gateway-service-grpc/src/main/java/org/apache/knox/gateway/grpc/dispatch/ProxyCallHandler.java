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

/**
 * Proxies one gRPC call to the backend: messages, half-close and cancellation flow from the client
 * to the backend; headers, messages and the final status with trailers flow back. Flow control
 * requests one message at a time in each direction so that backpressure carries end to end.
 */
final class ProxyCallHandler implements ServerCallHandler<byte[], byte[]> {

  private final Channel backend;
  private final MethodDescriptor<byte[], byte[]> method;

  ProxyCallHandler(Channel backend, MethodDescriptor<byte[], byte[]> method) {
    this.backend = backend;
    this.method = method;
  }

  @Override
  public ServerCall.Listener<byte[]> startCall(ServerCall<byte[], byte[]> serverCall, Metadata headers) {
    // Header policy (what reaches the backend) is applied by GrpcIdentityRequestWrapper before
    // the servlet adapter builds this metadata.
    CallOptions options = CallOptions.DEFAULT;
    final Deadline deadline = Context.current().getDeadline();
    if (deadline != null) {
      options = options.withDeadline(deadline);
    }
    final ClientCall<byte[], byte[]> clientCall = backend.newCall(method, options);
    final CallProxy proxy = new CallProxy(serverCall, clientCall);
    clientCall.start(proxy.backendListener, headers);
    serverCall.request(1);
    clientCall.request(1);
    return proxy.clientListener;
  }

  /* Joins the client-facing ServerCall and the backend ClientCall. A single lock serializes all
   * use of both calls, since the two listeners are invoked on different threads. */
  private static final class CallProxy {
    private final Object lock = new Object();
    private final ServerCall<byte[], byte[]> serverCall;
    private final ClientCall<byte[], byte[]> clientCall;
    private boolean needToRequestFromClient;
    private boolean needToRequestFromBackend;

    CallProxy(ServerCall<byte[], byte[]> serverCall, ClientCall<byte[], byte[]> clientCall) {
      this.serverCall = serverCall;
      this.clientCall = clientCall;
    }

    final ServerCall.Listener<byte[]> clientListener = new ServerCall.Listener<byte[]>() {
      @Override
      public void onMessage(byte[] message) {
        synchronized (lock) {
          clientCall.sendMessage(message);
          if (clientCall.isReady()) {
            serverCall.request(1);
          } else {
            needToRequestFromClient = true;
          }
        }
      }

      @Override
      public void onHalfClose() {
        synchronized (lock) {
          clientCall.halfClose();
        }
      }

      @Override
      public void onCancel() {
        synchronized (lock) {
          clientCall.cancel("Client cancelled the call", null);
        }
      }

      @Override
      public void onReady() {
        synchronized (lock) {
          if (needToRequestFromBackend) {
            needToRequestFromBackend = false;
            clientCall.request(1);
          }
        }
      }
    };

    final ClientCall.Listener<byte[]> backendListener = new ClientCall.Listener<byte[]>() {
      @Override
      public void onHeaders(Metadata headers) {
        synchronized (lock) {
          serverCall.sendHeaders(headers);
        }
      }

      @Override
      public void onMessage(byte[] message) {
        synchronized (lock) {
          serverCall.sendMessage(message);
          if (serverCall.isReady()) {
            clientCall.request(1);
          } else {
            needToRequestFromBackend = true;
          }
        }
      }

      @Override
      public void onClose(Status status, Metadata trailers) {
        synchronized (lock) {
          try {
            serverCall.close(status, trailers);
          } catch (IllegalStateException e) {
            // The client side already completed (for example it cancelled); nothing left to send.
          }
        }
      }

      @Override
      public void onReady() {
        synchronized (lock) {
          if (needToRequestFromClient) {
            needToRequestFromClient = false;
            serverCall.request(1);
          }
        }
      }
    };
  }
}
