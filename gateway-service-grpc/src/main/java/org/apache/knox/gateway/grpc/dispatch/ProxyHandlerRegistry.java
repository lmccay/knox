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

import io.grpc.Channel;
import io.grpc.HandlerRegistry;
import io.grpc.MethodDescriptor;
import io.grpc.ServerMethodDefinition;

import java.util.function.Function;

/**
 * Answers every method lookup with a pass-through handler that forwards the call to the backend
 * channel, so any method of any gRPC service routed to this dispatch is proxied.
 */
class ProxyHandlerRegistry extends HandlerRegistry {

  private final Channel backend;
  private final Function<String, GrpcCallAudit> calls;

  /**
   * @param backend the backend channel
   * @param calls looks up the {@link GrpcCallAudit} for a call id
   */
  ProxyHandlerRegistry(Channel backend, Function<String, GrpcCallAudit> calls) {
    this.backend = backend;
    this.calls = calls;
  }

  @Override
  public ServerMethodDefinition<?, ?> lookupMethod(String fullMethodName, String authority) {
    final MethodDescriptor<byte[], byte[]> method = MethodDescriptor.<byte[], byte[]>newBuilder()
        // UNKNOWN covers unary and all streaming kinds; the proxy never needs to tell them apart.
        .setType(MethodDescriptor.MethodType.UNKNOWN)
        .setFullMethodName(fullMethodName)
        .setRequestMarshaller(ByteMarshaller.INSTANCE)
        .setResponseMarshaller(ByteMarshaller.INSTANCE)
        .build();
    return ServerMethodDefinition.create(method, new ProxyCallHandler(backend, method, calls));
  }
}
