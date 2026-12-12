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
 * KNOX-3402 matrix M12 (baseline): M4 with {@code gateway.idle.timeout} set low; calls stay silent
 * for longer than the idle timeout while still active. These tests record current behavior, not
 * the desired behavior: Phase 1 must make the bidi case survive.
 */
public class GatewayGrpcIdleTimeoutFuncTest {

  private static final long IDLE_TIMEOUT_MILLIS = 3000;

  private static GrpcGatewayTestSupport support;
  private static Channel hdfs;

  @BeforeClass
  public static void setupSuite() throws Exception {
    support = new GrpcGatewayTestSupport("m12.Echo");
    support.getConfig().setGatewayIdleTimeout(IDLE_TIMEOUT_MILLIS);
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

  /*
   * Baseline: a server stream survives a silent gap longer than the idle timeout. The client has
   * half-closed, so the gateway has no read or write pending while the backend is silent.
   */
  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM12ServerStreamSurvivesQuietLongerThanIdleTimeout() {
    assertEquals(Arrays.asList("first", "second"), quietServerStream(hdfs, "m12.Echo", IDLE_TIMEOUT_MILLIS * 2));
  }

  /*
   * Baseline: a bidi stream on which neither side sends for longer than the idle timeout is cut,
   * because the gateway has a read pending. The client sees DEADLINE_EXCEEDED even though its own
   * deadline has not passed. Phase 1's stream idle timeout setting must make this pass.
   */
  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM12BidiQuietLongerThanIdleTimeoutIsCut() throws Exception {
    final BlockingQueue<String> received = new LinkedBlockingQueue<>();
    final CountDownLatch done = new CountDownLatch(1);
    final AtomicReference<Throwable> error = new AtomicReference<>();
    final StreamObserver<String> requests = ClientCalls.asyncBidiStreamingCall(
        hdfs.newCall(method("m12.Echo", "Bidi", MethodDescriptor.MethodType.BIDI_STREAMING),
            CallOptions.DEFAULT.withDeadlineAfter(TIMEOUT_SECONDS, TimeUnit.SECONDS)),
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
    requests.onNext("a");
    assertEquals("bidi:a", received.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    assertTrue("bidi call was not cut by the idle timeout",
        done.await(IDLE_TIMEOUT_MILLIS * 2, TimeUnit.MILLISECONDS));
    final Status status = Status.fromThrowable(error.get());
    assertEquals(Status.Code.DEADLINE_EXCEEDED, status.getCode());
    assertTrue(status.getDescription(), status.getDescription().contains("Idle timeout"));
  }
}
