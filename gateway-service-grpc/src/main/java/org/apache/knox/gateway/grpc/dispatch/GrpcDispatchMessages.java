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

import org.apache.knox.gateway.i18n.messages.Message;
import org.apache.knox.gateway.i18n.messages.MessageLevel;
import org.apache.knox.gateway.i18n.messages.Messages;
import org.apache.knox.gateway.i18n.messages.StackTrace;

@Messages(logger = "org.apache.knox.gateway.grpc")
public interface GrpcDispatchMessages {

  @Message(level = MessageLevel.INFO, text = "gRPC dispatch to backend {0} (route prefix {1}) initialized")
  void dispatchInitialized(String backend, String routePrefix);

  @Message(level = MessageLevel.ERROR, text = "Invalid gRPC dispatch configuration for backend {0}: {1}")
  void invalidBackendConfiguration(String url, @StackTrace(level = MessageLevel.DEBUG) Exception e);

  @Message(level = MessageLevel.WARN, text = "Rejecting non-gRPC request to gRPC service: content type {0}")
  void rejectingNonGrpcRequest(String contentType);

  @Message(level = MessageLevel.DEBUG, text = "Proxying gRPC call {0}")
  void proxyCallStarted(String method);

  @Message(level = MessageLevel.DEBUG, text = "gRPC call {0} closed with status {1}")
  void proxyCallClosed(String method, String code);

  @Message(level = MessageLevel.DEBUG, text = "gRPC call {0} cancelled by the client")
  void proxyCallCancelledByClient(String method);

  @Message(level = MessageLevel.WARN, text = "Interrupted while shutting down the gRPC backend channel for {0}")
  void channelShutdownInterrupted(String backend);
}
