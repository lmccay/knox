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

import io.grpc.Channel;
import org.apache.knox.test.TestUtils;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.apache.knox.gateway.GrpcGatewayTestSupport.anonymous;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.assertFullDuplexBidi;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.grpcService;
import static org.apache.knox.gateway.GrpcGatewayTestSupport.unary;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * KNOX-3402 matrix M2: gRPC through {@code TraceHandler} with request/response line, header and
 * body tracing enabled (all {@code org.apache.knox.gateway.http.*} loggers at TRACE), so
 * {@code TraceRequest.read()} and {@code TraceResponse.write()} observe every gRPC frame.
 */
public class GatewayGrpcTraceFuncTest {

  private static final String HTTP_LOGGER = "org.apache.knox.gateway.http";

  private static final List<String> traced = Collections.synchronizedList(new ArrayList<>());
  private static GrpcGatewayTestSupport support;
  private static Channel channel;
  private static AbstractAppender appender;
  private static Level originalLevel;

  @BeforeClass
  public static void setupSuite() throws Exception {
    final Logger logger = (Logger) LogManager.getLogger(HTTP_LOGGER);
    originalLevel = logger.getLevel();
    Configurator.setLevel(HTTP_LOGGER, Level.TRACE);
    appender = new AbstractAppender("grpc-trace-capture", null, null, true, Property.EMPTY_ARRAY) {
      @Override
      public void append(LogEvent event) {
        traced.add(event.getMessage().getFormattedMessage());
      }
    };
    appender.start();
    logger.addAppender(appender);

    support = new GrpcGatewayTestSupport("m2.Echo");
    support.writeTopology("m2", anonymous(), grpcService(support.backendUrl(), "m2.Echo"));
    support.startGateway();
    channel = support.channel(support.gatewayPort());
  }

  @AfterClass
  public static void cleanupSuite() throws Exception {
    try {
      if (support != null) {
        support.close();
      }
    } finally {
      ((Logger) LogManager.getLogger(HTTP_LOGGER)).removeAppender(appender);
      appender.stop();
      Configurator.setLevel(HTTP_LOGGER, originalLevel);
    }
  }

  @Before
  public void clearTrace() {
    traced.clear();
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM2UnaryWithBodyTracing() {
    assertEquals("m2.Echo:traced-request|user=anonymous|auth=false", unary(channel, "m2.Echo", "traced-request"));
    // The variant only means something if tracing actually saw the gRPC frames.
    assertTraced("|Request=POST /gateway/m2/grpctest/m2.Echo/Unary");
    assertTraced("|RequestBody[");
    assertTraced("traced-request");
    assertTraced("|ResponseBody[");
    assertTraced("m2.Echo:traced-request");
  }

  @Test(timeout = TestUtils.LONG_TIMEOUT)
  public void testM2BidiIsFullDuplexWithBodyTracing() throws Exception {
    assertFullDuplexBidi(channel, "m2.Echo");
    assertTraced("|Request=POST /gateway/m2/grpctest/m2.Echo/Bidi");
  }

  private static void assertTraced(String fragment) {
    synchronized (traced) {
      assertTrue("no trace containing '" + fragment + "' in " + traced,
          traced.stream().anyMatch(message -> message.contains(fragment)));
    }
  }
}
