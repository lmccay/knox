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
import io.grpc.ClientCall;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Deadline;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** The pass-through proxy between a front server (standing in for the servlet adapter) and a backend. */
public class ProxyCallHandlerTest {

  private static final long TIMEOUT_SECONDS = 10;
  private static final String SERVICE = "t.S";
  private static final MethodDescriptor.Marshaller<String> STRING = new MethodDescriptor.Marshaller<String>() {
    @Override
    public InputStream stream(String value) {
      return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public String parse(InputStream stream) {
      try {
        return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  };
  private static final Context.Key<Metadata> HEADERS = Context.key("headers");
  private static final Metadata.Key<String> CALL_ID =
      Metadata.Key.of(GrpcDispatchFilter.CALL_ID_HEADER, Metadata.ASCII_STRING_MARSHALLER);

  private final Map<String, GrpcCallAudit> calls = new ConcurrentHashMap<>();
  private final CountDownLatch backendCancelled = new CountDownLatch(1);
  private Server backend;
  private ManagedChannel backendChannel;
  private Server front;
  private ManagedChannel client;

  @Before
  public void setUp() throws Exception {
    backend = NettyServerBuilder.forPort(0)
        .addService(ServerInterceptors.intercept(backendService(), new HeaderCapture()))
        .build().start();
    backendChannel = NettyChannelBuilder.forAddress("localhost", backend.getPort()).usePlaintext().build();
    front = proxy(backendChannel);
    client = NettyChannelBuilder.forAddress("localhost", front.getPort()).usePlaintext().build();
  }

  @After
  public void tearDown() throws Exception {
    for (ManagedChannel channel : new ManagedChannel[] {client, backendChannel}) {
      if (channel != null) {
        channel.shutdownNow().awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      }
    }
    for (Server server : new Server[] {front, backend}) {
      if (server != null) {
        server.shutdownNow().awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      }
    }
  }

  @Test(timeout = 30000)
  public void testAllCallTypes() throws Exception {
    assertEquals("unary:a", ClientCalls.blockingUnaryCall(client, method("Unary", MethodDescriptor.MethodType.UNARY),
        CallOptions.DEFAULT, "a"));

    final List<String> split = new ArrayList<>();
    final Iterator<String> responses = ClientCalls.blockingServerStreamingCall(client,
        method("ServerStream", MethodDescriptor.MethodType.SERVER_STREAMING), CallOptions.DEFAULT, "abc");
    responses.forEachRemaining(split::add);
    assertEquals(Arrays.asList("a", "b", "c"), split);

    final Collector joined = new Collector();
    final StreamObserver<String> requests = ClientCalls.asyncClientStreamingCall(
        client.newCall(method("ClientStream", MethodDescriptor.MethodType.CLIENT_STREAMING), CallOptions.DEFAULT), joined);
    requests.onNext("x");
    requests.onNext("y");
    requests.onCompleted();
    assertEquals("x+y", joined.received.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    assertTrue(joined.done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));

    // Full duplex: each reply arrives before the next request is sent.
    final Collector echoed = new Collector();
    final StreamObserver<String> bidi = ClientCalls.asyncBidiStreamingCall(
        client.newCall(method("Bidi", MethodDescriptor.MethodType.BIDI_STREAMING), CallOptions.DEFAULT), echoed);
    for (String message : new String[] {"1", "2", "3"}) {
      bidi.onNext(message);
      assertEquals("bidi:" + message, echoed.received.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }
    bidi.onCompleted();
    assertTrue(echoed.done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    assertNull(echoed.error.get());
  }

  @Test(timeout = 30000)
  public void testDeadlineIsPropagated() {
    final long remaining = Long.parseLong(ClientCalls.blockingUnaryCall(client,
        method("Deadline", MethodDescriptor.MethodType.UNARY), CallOptions.DEFAULT.withDeadlineAfter(5, TimeUnit.SECONDS), ""));
    assertTrue("backend deadline " + remaining, remaining > 0 && remaining <= 5000);
    assertEquals("none", ClientCalls.blockingUnaryCall(client,
        method("Deadline", MethodDescriptor.MethodType.UNARY), CallOptions.DEFAULT, ""));
  }

  @Test(timeout = 30000)
  public void testClientCancelReachesBackendAndIsRecorded() throws Exception {
    final GrpcCallAudit call = track("cancel");
    final Collector collector = new Collector();
    final ClientCall<String, String> clientCall =
        withCallId(client.newCall(method("Hang", MethodDescriptor.MethodType.SERVER_STREAMING), CallOptions.DEFAULT), "cancel");
    ClientCalls.asyncServerStreamingCall(clientCall, "", collector);
    assertEquals("started", collector.received.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    clientCall.cancel("test cancels", null);
    assertTrue("backend did not see the cancellation", backendCancelled.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    awaitStatus(call);
    assertEquals(Status.Code.CANCELLED, call.status().getCode());
  }

  @Test(timeout = 30000)
  public void testBackendErrorReachesClientAndIsRecorded() throws Exception {
    final GrpcCallAudit call = track("abort");
    final Collector collector = new Collector();
    final StreamObserver<String> requests = ClientCalls.asyncBidiStreamingCall(
        withCallId(client.newCall(method("Abort", MethodDescriptor.MethodType.BIDI_STREAMING), CallOptions.DEFAULT), "abort"),
        collector);
    requests.onNext("a");
    assertEquals("partial", collector.received.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    assertTrue(collector.done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    assertEquals(Status.Code.ABORTED, Status.fromThrowable(collector.error.get()).getCode());
    assertEquals("backend gave up", Status.fromThrowable(collector.error.get()).getDescription());
    assertEquals(Status.Code.ABORTED, call.status().getCode());
  }

  @Test(timeout = 30000)
  public void testUnreachableBackendIsUnavailable() throws Exception {
    final int port;
    try (ServerSocket socket = new ServerSocket(0)) {
      port = socket.getLocalPort();
    }
    final ManagedChannel nowhere = NettyChannelBuilder.forAddress("localhost", port).usePlaintext().build();
    final Server unreachable = proxy(nowhere);
    final ManagedChannel toUnreachable = NettyChannelBuilder.forAddress("localhost", unreachable.getPort()).usePlaintext().build();
    try {
      track("unavailable");
      ClientCalls.blockingUnaryCall(withCallId(toUnreachable.newCall(
          method("Unary", MethodDescriptor.MethodType.UNARY), CallOptions.DEFAULT), "unavailable"), "a");
      fail("expected UNAVAILABLE");
    } catch (StatusRuntimeException e) {
      assertEquals(Status.Code.UNAVAILABLE, e.getStatus().getCode());
      assertEquals(Status.Code.UNAVAILABLE, calls.get("unavailable").status().getCode());
    } finally {
      toUnreachable.shutdownNow();
      unreachable.shutdownNow();
      nowhere.shutdownNow();
    }
  }

  @Test(timeout = 30000)
  public void testCallIdIsUsedAndNotForwarded() throws Exception {
    final GrpcCallAudit call = track("ids");
    final Metadata headers = new Metadata();
    headers.put(Metadata.Key.of("x-app", Metadata.ASCII_STRING_MARSHALLER), "1");
    final String keys = ClientCalls.blockingUnaryCall(withCallId(withHeaders(
        client.newCall(method("Headers", MethodDescriptor.MethodType.UNARY), CallOptions.DEFAULT), headers), "ids"), "");
    assertEquals("x-app", keys);
    awaitStatus(call);
    assertTrue(call.status().isOk());
  }

  @Test(timeout = 30000)
  public void testUntrackedCallIsProxied() {
    assertSame(GrpcCallAudit.UNTRACKED, lookup(null));
    assertSame(GrpcCallAudit.UNTRACKED, lookup("unknown"));
    assertEquals("unary:b", ClientCalls.blockingUnaryCall(client, method("Unary", MethodDescriptor.MethodType.UNARY),
        CallOptions.DEFAULT, "b"));
    assertFalse(calls.containsKey("unknown"));
  }

  private Server proxy(ManagedChannel channel) throws IOException {
    return NettyServerBuilder.forPort(0)
        .fallbackHandlerRegistry(new ProxyHandlerRegistry(channel, this::lookup))
        .build().start();
  }

  private GrpcCallAudit lookup(String id) {
    final GrpcCallAudit call = id == null ? null : calls.get(id);
    return call == null ? GrpcCallAudit.UNTRACKED : call;
  }

  private GrpcCallAudit track(String id) {
    final GrpcCallAudit call = new GrpcCallAudit("/test", null, null, null);
    calls.put(id, call);
    return call;
  }

  private static void awaitStatus(GrpcCallAudit call) throws InterruptedException {
    final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
    while (call.status() == null && System.nanoTime() < deadline) {
      TimeUnit.MILLISECONDS.sleep(20);
    }
    assertNotNull("no status recorded", call.status());
  }

  private static <Q, R> ClientCall<Q, R> withCallId(ClientCall<Q, R> call, String id) {
    final Metadata headers = new Metadata();
    headers.put(CALL_ID, id);
    return withHeaders(call, headers);
  }

  private static <Q, R> ClientCall<Q, R> withHeaders(ClientCall<Q, R> call, Metadata extra) {
    return new io.grpc.ForwardingClientCall.SimpleForwardingClientCall<Q, R>(call) {
      @Override
      public void start(Listener<R> listener, Metadata headers) {
        headers.merge(extra);
        super.start(listener, headers);
      }
    };
  }

  private static MethodDescriptor<String, String> method(String name, MethodDescriptor.MethodType type) {
    return MethodDescriptor.<String, String>newBuilder()
        .setType(type)
        .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE, name))
        .setRequestMarshaller(STRING)
        .setResponseMarshaller(STRING)
        .build();
  }

  private ServerServiceDefinition backendService() {
    return ServerServiceDefinition.builder(SERVICE)
        .addMethod(method("Unary", MethodDescriptor.MethodType.UNARY), ServerCalls.asyncUnaryCall((request, responses) -> {
          responses.onNext("unary:" + request);
          responses.onCompleted();
        }))
        .addMethod(method("ServerStream", MethodDescriptor.MethodType.SERVER_STREAMING),
            ServerCalls.asyncServerStreamingCall((request, responses) -> {
              for (char c : request.toCharArray()) {
                responses.onNext(String.valueOf(c));
              }
              responses.onCompleted();
            }))
        .addMethod(method("ClientStream", MethodDescriptor.MethodType.CLIENT_STREAMING),
            ServerCalls.asyncClientStreamingCall(responses -> new StreamObserver<String>() {
              private final List<String> parts = new ArrayList<>();

              @Override
              public void onNext(String value) {
                parts.add(value);
              }

              @Override
              public void onError(Throwable t) {
              }

              @Override
              public void onCompleted() {
                responses.onNext(String.join("+", parts));
                responses.onCompleted();
              }
            }))
        .addMethod(method("Bidi", MethodDescriptor.MethodType.BIDI_STREAMING),
            ServerCalls.asyncBidiStreamingCall(responses -> new StreamObserver<String>() {
              @Override
              public void onNext(String value) {
                responses.onNext("bidi:" + value);
              }

              @Override
              public void onError(Throwable t) {
              }

              @Override
              public void onCompleted() {
                responses.onCompleted();
              }
            }))
        .addMethod(method("Deadline", MethodDescriptor.MethodType.UNARY), ServerCalls.asyncUnaryCall((request, responses) -> {
          final Deadline deadline = Context.current().getDeadline();
          responses.onNext(deadline == null ? "none" : Long.toString(deadline.timeRemaining(TimeUnit.MILLISECONDS)));
          responses.onCompleted();
        }))
        .addMethod(method("Hang", MethodDescriptor.MethodType.SERVER_STREAMING),
            ServerCalls.asyncServerStreamingCall((request, responses) -> {
              Context.current().addListener(context -> backendCancelled.countDown(), Runnable::run);
              responses.onNext("started");
            }))
        .addMethod(method("Abort", MethodDescriptor.MethodType.BIDI_STREAMING),
            ServerCalls.asyncBidiStreamingCall(responses -> new StreamObserver<String>() {
              @Override
              public void onNext(String value) {
                responses.onNext("partial");
                responses.onError(Status.ABORTED.withDescription("backend gave up").asRuntimeException());
              }

              @Override
              public void onError(Throwable t) {
              }

              @Override
              public void onCompleted() {
              }
            }))
        .addMethod(method("Headers", MethodDescriptor.MethodType.UNARY), ServerCalls.asyncUnaryCall((request, responses) -> {
          responses.onNext(new TreeSet<>(HEADERS.get().keys()).stream()
              .filter(key -> !key.startsWith("grpc-") && !"user-agent".equals(key) && !"content-type".equals(key))
              .collect(Collectors.joining(",")));
          responses.onCompleted();
        }))
        .build();
  }

  private static final class HeaderCapture implements ServerInterceptor {
    @Override
    public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers,
                                                       ServerCallHandler<Q, R> next) {
      return Contexts.interceptCall(Context.current().withValue(HEADERS, headers), call, headers, next);
    }
  }

  private static final class Collector implements StreamObserver<String> {
    final BlockingQueue<String> received = new LinkedBlockingQueue<>();
    final AtomicReference<Throwable> error = new AtomicReference<>();
    final CountDownLatch done = new CountDownLatch(1);

    @Override
    public void onNext(String value) {
      received.add(value);
    }

    @Override
    public void onError(Throwable t) {
      error.set(t);
      done.countDown();
    }

    @Override
    public void onCompleted() {
      done.countDown();
    }
  }
}
