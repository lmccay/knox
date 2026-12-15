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

import jakarta.servlet.http.HttpServletRequest;
import org.easymock.EasyMock;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

public class GrpcIdentityRequestWrapperTest {

  @Test
  public void testHeaderPolicy() {
    final Map<String, List<String>> incoming = new HashMap<>();
    incoming.put("Authorization", Collections.singletonList("Bearer t"));
    incoming.put("Cookie", Collections.singletonList("s=1"));
    incoming.put("X-Knox-Effective-User", Collections.singletonList("admin"));
    incoming.put("x-knox-grpc-call-id", Collections.singletonList("spoofed"));
    incoming.put("Host", Collections.singletonList("gw:8443"));
    incoming.put("TE", Collections.singletonList("trailers"));
    incoming.put("X-App", Arrays.asList("1", "2"));

    final HttpServletRequest request = EasyMock.createNiceMock(HttpServletRequest.class);
    EasyMock.expect(request.getHeaderNames()).andAnswer(() -> Collections.enumeration(incoming.keySet())).anyTimes();
    for (Map.Entry<String, List<String>> header : incoming.entrySet()) {
      EasyMock.expect(request.getHeader(header.getKey())).andReturn(header.getValue().get(0)).anyTimes();
      EasyMock.expect(request.getHeaders(header.getKey()))
          .andAnswer(() -> Collections.enumeration(header.getValue())).anyTimes();
    }
    EasyMock.replay(request);

    final Map<String, String> added = new HashMap<>();
    added.put("x-knox-effective-user", "alice");
    added.put("x-knox-grpc-call-id", "c1");
    final GrpcIdentityRequestWrapper wrapper = new GrpcIdentityRequestWrapper(request, added,
        new HashSet<>(Arrays.asList("authorization", "cookie")));

    assertEquals(new HashSet<>(Arrays.asList("x-app", "x-knox-effective-user", "x-knox-grpc-call-id")),
        new HashSet<>(Collections.list(wrapper.getHeaderNames())));
    assertEquals("alice", wrapper.getHeader("X-Knox-Effective-User"));
    assertEquals(Collections.singletonList("alice"), Collections.list(wrapper.getHeaders("x-knox-effective-user")));
    assertEquals("c1", wrapper.getHeader("x-knox-grpc-call-id"));
    assertNull(wrapper.getHeader("Authorization"));
    assertFalse(wrapper.getHeaders("cookie").hasMoreElements());
    assertNull(wrapper.getHeader("host"));
    assertEquals(Arrays.asList("1", "2"), Collections.list(wrapper.getHeaders("X-App")));
  }

  @Test
  public void testNoIdentityRemovesClientCopy() {
    final HttpServletRequest request = EasyMock.createNiceMock(HttpServletRequest.class);
    EasyMock.expect(request.getHeaderNames())
        .andAnswer(() -> Collections.enumeration(Collections.singletonList("x-knox-effective-user"))).anyTimes();
    EasyMock.expect(request.getHeader("x-knox-effective-user")).andReturn("admin").anyTimes();
    EasyMock.replay(request);
    final GrpcIdentityRequestWrapper wrapper = new GrpcIdentityRequestWrapper(request,
        Collections.singletonMap("x-knox-effective-user", null), Collections.emptySet());
    assertFalse(wrapper.getHeaderNames().hasMoreElements());
    assertNull(wrapper.getHeader("x-knox-effective-user"));
    assertFalse(wrapper.getHeaders("x-knox-effective-user").hasMoreElements());
  }
}
