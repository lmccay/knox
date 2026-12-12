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
import org.apache.knox.test.TestUtils;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.Arrays;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.apache.knox.gateway.GrpcGatewayTestSupport.TIMEOUT_SECONDS;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.acls;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.basic;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.grpcService;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.method;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.quietServerStream;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.shiro;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * KNOX-3402 matrix M12: M4 with a low connector idle timeout ({@code gateway.idle.timeout}, 3 s)
 * and a longer HTTP/2 stream idle timeout ({@code gateway.http2.stream.idle.timeout}, 10 s).
 * Long-quiet calls outlive the connector idle timeout and are bounded by the stream idle timeout.
 */
public class GatewayGrpcIdleTimeoutFuncTest {

  private static final long IDLE_TIMEOUT_MILLIS = 3000;
  private static final long STREAM_IDLE_TIMEOUT_MILLIS = 10000;

  private static GrpcGatewayTestSupport support;
  private static Channel hdfs;

  @BeforeClass
  public static void setupSuite() throws Exception {
    support = new GrpcGatewayTestSupport("m12.Echo");
    support.getConfig().setGatewayIdleTimeout(IDLE_TIMEOUT_MILLIS);
    support.getConfig().setHttp2StreamIdleTimeout(STREAM_IDLE_TIMEOUT_MILLIS);
    support.writeTopology("m12", shiro(support.ldapUrl()) + acls("hdfs;*;*"), grpcService(support.backendUrl(), "m12.Echo"));
    support.startGateway();
    hdfs = basic(support.channel(support.gatewayPort()), "hdfs", "hdfs-password");
  }

  @AfterClass
  public static void cleanupSuite() throws Exception {
    if (support != null) {
      support.close();
    }
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM12QuietShorterThanIdleTimeout() {
    assertEquals(Arrays.asList("first", "second"), quietServerStream(hdfs, "m12.Echo", IDLE_TIMEOUT_MILLIS / 3));
  }

  /* A server stream (client half-closed, nothing pending at the gateway) survives a quiet backend. */
  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM12ServerStreamSurvivesQuietLongerThanIdleTimeout() {
    assertEquals(Arrays.asList("first", "second"), quietServerStream(hdfs, "m12.Echo", IDLE_TIMEOUT_MILLIS * 2));
  }

  /* A quiet bidi stream (read pending at the gateway) outlives the connector idle timeout. */
  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM12BidiSurvivesQuietLongerThanConnectorIdleTimeout() throws Exception {
    final BidiCall call = new BidiCall();
    call.send("a");
    assertEquals("bidi:a", call.next());
    TimeUnit.MILLISECONDS.sleep(IDLE_TIMEOUT_MILLIS * 2);
    call.send("b");
    assertEquals("bidi:b", call.next());
    call.complete();
  }

  /* The stream idle timeout still bounds a bidi stream on which neither side sends. */
  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM12BidiQuietLongerThanStreamIdleTimeoutIsCut() throws Exception {
    final BidiCall call = new BidiCall();
    call.send("a");
    assertEquals("bidi:a", call.next());
    assertTrue("bidi call was not cut by the stream idle timeout",
        call.done.await(STREAM_IDLE_TIMEOUT_MILLIS * 2, TimeUnit.MILLISECONDS));
    // grpc-servlet reports Jetty's idle timeout as DEADLINE_EXCEEDED (Phase 2 may map it).
    final Status status = Status.fromThrowable(call.error.get());
    assertEquals(Status.Code.DEADLINE_EXCEEDED, status.getCode());
    assertTrue(status.getDescription(), status.getDescription().contains(STREAM_IDLE_TIMEOUT_MILLIS + " ms"));
  }

  private static final class BidiCall {
    final BlockingQueue<String> received = new LinkedBlockingQueue<>();
    final CountDownLatch done = new CountDownLatch(1);
    final AtomicReference<Throwable> error = new AtomicReference<>();
    final StreamObserver<String> requests;

    BidiCall() {
      requests = ClientCalls.asyncBidiStreamingCall(
          hdfs.newCall(method("m12.Echo", "Bidi", MethodDescriptor.MethodType.BIDI_STREAMING),
              CallOptions.DEFAULT.withDeadlineAfter(TIMEOUT_SECONDS * 2, TimeUnit.SECONDS)),
          new StreamObserver<String>() {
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
          });
    }

    void send(String message) {
      requests.onNext(message);
    }

    String next() throws InterruptedException {
      final String value = received.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      if (value == null && error.get() != null) {
        throw new AssertionError("bidi call failed", error.get());
      }
      return value;
    }

    void complete() throws InterruptedException {
      requests.onCompleted();
      assertTrue("bidi call did not complete", done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
      if (error.get() != null) {
        throw new AssertionError("bidi call failed", error.get());
      }
    }
  }
}
