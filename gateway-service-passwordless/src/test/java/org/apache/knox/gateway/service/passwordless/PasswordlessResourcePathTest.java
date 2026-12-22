/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with this
 * work for additional information regarding copyright ownership. The ASF
 * licenses this file to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */
package org.apache.knox.gateway.service.passwordless;

import jakarta.ws.rs.Path;

import org.apache.knox.gateway.service.passwordless.deploy.PasswordlessServiceDeploymentContributor;
import org.junit.Assert;
import org.junit.Test;

/**
 * Pins the agreement between three values that must describe the same URL but live in
 * different files:
 *
 * <ol>
 *   <li>the JAX-RS {@code @Path} on {@link PasswordlessResource}, which decides where the
 *       endpoint is actually served;</li>
 *   <li>the route pattern in {@link PasswordlessServiceDeploymentContributor}, which decides
 *       whether a request reaches it at all;</li>
 *   <li>{@code jwt.unauthenticated.path.list} in the topology, which decides whether an
 *       unauthenticated caller is let through.</li>
 * </ol>
 *
 * <p>When these disagree the failure is a 401 with nothing in the logs to explain it, because
 * {@code AuthFilterUtils.doesRequestContainUnauthPath} compares pathInfo with
 * {@link String#equals} -- no globbing, no prefix matching, no diagnostic. A mismatch is
 * silent, so it is worth a test rather than a comment.
 */
public class PasswordlessResourcePathTest {

  @Test
  public void testResourcePathMatchesTheDeclaredBasePath() {
    final Path annotation = PasswordlessResource.class.getAnnotation(Path.class);

    Assert.assertNotNull("The resource must be annotated with @Path.", annotation);
    Assert.assertEquals("The @Path must come from the shared constant so it cannot drift.",
        PasswordlessConstants.BASE_RESOURCE_PATH, annotation.value());
  }

  /**
   * The route pattern has to cover the resource path, or requests never reach the resource.
   */
  @Test
  public void testRoutePatternCoversTheResourcePath() {
    final String[] patterns = new TestableContributor().patterns();

    Assert.assertEquals(1, patterns.length);
    final String prefix = patterns[0].substring(0, patterns[0].indexOf("**"));

    Assert.assertTrue("Route pattern '" + patterns[0] + "' does not cover resource path '"
            + PasswordlessConstants.BASE_RESOURCE_PATH + "'.",
        PasswordlessConstants.BASE_RESOURCE_PATH.startsWith(prefix));
  }

  /**
   * The unauthenticated path is compared against pathInfo, which always has a leading slash.
   * Omitting it is the mistake that produces an unexplained 401.
   */
  @Test
  public void testUnauthenticatedPathIsTheResourcePathWithALeadingSlash() {
    Assert.assertTrue("The unauthenticated path must start with a slash to match pathInfo.",
        PasswordlessConstants.UNAUTHENTICATED_PATH.startsWith("/"));
    Assert.assertEquals('/' + PasswordlessConstants.BASE_RESOURCE_PATH,
        PasswordlessConstants.UNAUTHENTICATED_PATH);
  }

  /**
   * JAX-RS resolves a leading slash against the servlet root, which would move the endpoint
   * away from the route pattern.
   */
  @Test
  public void testBaseResourcePathHasNoLeadingSlash() {
    Assert.assertFalse("The @Path value must be relative to the service route.",
        PasswordlessConstants.BASE_RESOURCE_PATH.startsWith("/"));
  }

  /**
   * The service shares a topology with KNOXSSO, whose resources are served from {@code api/**}.
   * Without a distinct prefix the two routes collide.
   */
  @Test
  public void testResourcePathIsPrefixedToAvoidCollidingWithKnoxSso() {
    Assert.assertTrue("The path must carry the passwordless/ prefix to coexist with KNOXSSO.",
        PasswordlessConstants.BASE_RESOURCE_PATH.startsWith("passwordless/"));
  }

  /** Exposes the protected pattern accessor for assertion. */
  private static final class TestableContributor extends PasswordlessServiceDeploymentContributor {
    String[] patterns() {
      return getPatterns();
    }
  }
}
