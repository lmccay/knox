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
package org.apache.knox.gateway.provider.federation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import javax.security.auth.Subject;

import org.apache.commons.codec.binary.Base64;
import org.apache.commons.codec.digest.HmacAlgorithms;
import org.apache.knox.gateway.config.GatewayConfig;
import org.apache.knox.gateway.provider.federation.jwt.filter.JWTFederationFilter;
import org.apache.knox.gateway.security.SubjectUtils;
import org.apache.knox.gateway.services.ServiceLifecycleException;
import org.apache.knox.gateway.services.security.token.KnoxToken;
import org.apache.knox.gateway.services.security.token.TokenMetadata;
import org.apache.knox.gateway.services.security.token.TokenStateService;
import org.apache.knox.gateway.services.security.token.UnknownTokenException;
import org.apache.knox.gateway.services.security.token.impl.JWT;
import org.apache.knox.gateway.services.security.token.impl.JWTToken;
import org.apache.knox.gateway.services.security.token.impl.TokenMAC;
import org.easymock.EasyMock;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

/**
 * Covers single-use passcode tokens, which back the passwordless "magic link" flow:
 * a passcode marked {@link TokenMetadata#isOneTimeUse()} must authenticate exactly
 * once and be rejected on every subsequent presentation.
 *
 * <p>Also covers typing of passcodes supplied via the configured query parameter,
 * which is how a magic link carries its credential.
 */
public class OneTimeUsePasscodeFederationFilterTest {

  private static final String SERVICE_URL = "https://localhost:8888/gateway/passwordless/api/v1/websso";
  private static final String QUERY_PARAM_NAME = "t";
  private static final String USER_NAME = "alice@corp.example.com";

  private TestJWTFederationFilter handler;
  private ConsumingTokenStateService tss;
  private TokenMAC tokenMAC;

  @Before
  public void setUp() throws Exception {
    handler = new TestJWTFederationFilter();
    tss = new ConsumingTokenStateService();
    handler.setTokenStateService(tss);
    tokenMAC = new TokenMAC(HmacAlgorithms.HMAC_SHA_256.getName(),
        "sPj8FCgQhCEi6G18kBfpswxYSki33plbelGLs0hMSbk".toCharArray());
    handler.setTokenMac(tokenMAC);

    final Properties props = new Properties();
    props.setProperty(TokenStateService.CONFIG_SERVER_MANAGED, "true");
    props.setProperty(JWTFederationFilter.KNOX_TOKEN_QUERY_PARAM_NAME, QUERY_PARAM_NAME);
    handler.init(new TestFilterConfig(props));
  }

  @After
  public void tearDown() {
    handler.destroy();
  }

  /**
   * Mint a passcode token in the state service and return its wire representation.
   */
  private String issuePasscodeToken(final String userName, final boolean oneTimeUse) {
    final String tokenId = UUID.randomUUID().toString();
    final String passcode = UUID.randomUUID().toString();
    final long issueTime = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(1);
    final long expiration = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(10);

    tss.addToken(tokenId, issueTime, expiration);

    final TokenMetadata metadata = new TokenMetadata(userName, "magic link");
    metadata.setPasscode(tokenMAC.hash(tokenId, issueTime, userName, passcode));
    metadata.setOneTimeUse(oneTimeUse);
    tss.addMetadata(tokenId, metadata);

    return generatePasscodeField(tokenId, passcode);
  }

  /**
   * Same encoding the token service applies on the wire:
   * {@code Base64(Base64(tokenId)::Base64(passcode))}.
   */
  private String generatePasscodeField(final String tokenId, final String passcode) {
    final String base64TokenIdPasscode =
        Base64.encodeBase64String(tokenId.getBytes(StandardCharsets.UTF_8)) + "::"
            + Base64.encodeBase64String(passcode.getBytes(StandardCharsets.UTF_8));
    return Base64.encodeBase64String(base64TokenIdPasscode.getBytes(StandardCharsets.UTF_8));
  }

  private HttpServletRequest newQueryParamRequest(final String passcodeField) {
    final HttpServletRequest request = EasyMock.createNiceMock(HttpServletRequest.class);
    // No Authorization header: the credential arrives purely as a query parameter.
    EasyMock.expect(request.getHeader("Authorization")).andReturn(null).anyTimes();
    EasyMock.expect(request.getParameter(QUERY_PARAM_NAME)).andReturn(passcodeField).anyTimes();
    EasyMock.expect(request.getRequestURL()).andReturn(new StringBuffer(SERVICE_URL)).anyTimes();
    EasyMock.expect(request.getPathInfo()).andReturn("/api/v1/websso").anyTimes();
    EasyMock.expect(request.getQueryString()).andReturn(QUERY_PARAM_NAME + '=' + passcodeField).anyTimes();
    // doFilter stashes validated metadata here, so the mock must behave like a real attribute map.
    final Map<String, Object> attributes = new ConcurrentHashMap<>();
    request.setAttribute(EasyMock.anyString(), EasyMock.anyObject());
    EasyMock.expectLastCall().andAnswer(() -> {
      final Object[] args = EasyMock.getCurrentArguments();
      if (args[1] != null) {
        attributes.put((String) args[0], args[1]);
      }
      return null;
    }).anyTimes();
    EasyMock.expect(request.getAttribute(EasyMock.anyString()))
        .andAnswer(() -> attributes.get((String) EasyMock.getCurrentArguments()[0])).anyTimes();
    EasyMock.replay(request);
    return request;
  }

  private HttpServletResponse newResponse() throws IOException {
    final HttpServletResponse response = EasyMock.createNiceMock(HttpServletResponse.class);
    EasyMock.expect(response.encodeRedirectURL(SERVICE_URL)).andReturn(SERVICE_URL).anyTimes();
    EasyMock.replay(response);
    return response;
  }

  @Test
  public void testOneTimeUsePasscodeAuthenticatesOnce() throws Exception {
    final String passcodeField = issuePasscodeToken(USER_NAME, true);

    final RecordingFilterChain chain = new RecordingFilterChain();
    handler.doFilter(newQueryParamRequest(passcodeField), newResponse(), chain);

    Assert.assertTrue("A valid one-time-use passcode should authenticate.", chain.wasDoFilterCalled());
    Assert.assertNotNull("A subject must be established.", chain.getSubject());
    Assert.assertEquals("The subject must carry the identity the token was issued for.",
        USER_NAME, SubjectUtils.getPrimaryPrincipalName(chain.getSubject()));
  }

  @Test
  public void testOneTimeUsePasscodeIsRejectedOnReplay() throws Exception {
    final String passcodeField = issuePasscodeToken(USER_NAME, true);

    final RecordingFilterChain firstUse = new RecordingFilterChain();
    handler.doFilter(newQueryParamRequest(passcodeField), newResponse(), firstUse);
    Assert.assertTrue("Precondition: the first use should succeed.", firstUse.wasDoFilterCalled());

    final RecordingFilterChain replay = new RecordingFilterChain();
    handler.doFilter(newQueryParamRequest(passcodeField), newResponse(), replay);

    Assert.assertFalse("A one-time-use passcode must not authenticate twice.", replay.wasDoFilterCalled());
    Assert.assertNull("No subject should be established for a replayed passcode.", replay.getSubject());
  }

  /**
   * The verification cache short-circuits passcode comparison for tokens it has already
   * verified. If a consumed token's record were left behind, the replay above would skip
   * validation entirely -- so assert the token truly left the state service.
   */
  @Test
  public void testOneTimeUsePasscodeIsRemovedFromTokenState() throws Exception {
    final String passcodeField = issuePasscodeToken(USER_NAME, true);

    final RecordingFilterChain chain = new RecordingFilterChain();
    handler.doFilter(newQueryParamRequest(passcodeField), newResponse(), chain);

    Assert.assertTrue("Precondition: the first use should succeed.", chain.wasDoFilterCalled());
    Assert.assertEquals("The redeemed token should have been consumed exactly once.",
        1, tss.getConsumedCount());
    Assert.assertTrue("No token state should remain after consumption.", tss.isEmpty());
  }

  @Test
  public void testReusablePasscodeAuthenticatesRepeatedly() throws Exception {
    final String passcodeField = issuePasscodeToken(USER_NAME, false);

    for (int i = 1; i <= 3; i++) {
      final RecordingFilterChain chain = new RecordingFilterChain();
      handler.doFilter(newQueryParamRequest(passcodeField), newResponse(), chain);
      Assert.assertTrue("A passcode not marked one-time-use should still authenticate on use " + i,
          chain.wasDoFilterCalled());
    }

    Assert.assertEquals("A reusable passcode must never be consumed.", 0, tss.getConsumedCount());
  }

  /**
   * Concurrent redemption of the same link -- e.g. an email client prefetching the URL
   * while the user clicks it -- must yield exactly one authenticated request.
   */
  @Test
  public void testConcurrentRedemptionYieldsExactlyOneSuccess() throws Exception {
    final String passcodeField = issuePasscodeToken(USER_NAME, true);

    final int threads = 8;
    final CountDownLatch startLine = new CountDownLatch(1);
    final List<Callable<Boolean>> redemptions = new ArrayList<>();
    for (int i = 0; i < threads; i++) {
      redemptions.add(() -> {
        final RecordingFilterChain chain = new RecordingFilterChain();
        final HttpServletRequest request = newQueryParamRequest(passcodeField);
        final HttpServletResponse response = newResponse();
        startLine.await();
        handler.doFilter(request, response, chain);
        return chain.wasDoFilterCalled();
      });
    }

    final ExecutorService executor = Executors.newFixedThreadPool(threads);
    try {
      final List<Future<Boolean>> futures = new ArrayList<>();
      for (Callable<Boolean> redemption : redemptions) {
        futures.add(executor.submit(redemption));
      }
      startLine.countDown();

      int successes = 0;
      for (Future<Boolean> future : futures) {
        if (Boolean.TRUE.equals(future.get(30, TimeUnit.SECONDS))) {
          successes++;
        }
      }

      Assert.assertEquals("Exactly one concurrent redemption of a single-use passcode may succeed.",
          1, successes);
      Assert.assertEquals("The token should have been consumed exactly once.", 1, tss.getConsumedCount());
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  public void testGarbledQueryParamPasscodeIsRejected() throws Exception {
    final RecordingFilterChain chain = new RecordingFilterChain();
    handler.doFilter(newQueryParamRequest("this-is-not-a-passcode"), newResponse(), chain);

    Assert.assertFalse("A malformed passcode must not authenticate.", chain.wasDoFilterCalled());
    Assert.assertNull("No subject should be established for a malformed passcode.", chain.getSubject());
  }

  /**
   * Records whether the chain ran, and the Subject it ran under. The concurrency test
   * reads these from a different thread than the one that wrote them, hence the atomics.
   */
  private static class RecordingFilterChain implements FilterChain {
    private final AtomicBoolean doFilterCalled = new AtomicBoolean();
    private final AtomicReference<Subject> subject = new AtomicReference<>();

    @Override
    public void doFilter(ServletRequest request, ServletResponse response) {
      doFilterCalled.set(true);
      subject.set(SubjectUtils.getCurrentSubject());
    }

    boolean wasDoFilterCalled() {
      return doFilterCalled.get();
    }

    Subject getSubject() {
      return subject.get();
    }
  }

  /**
   * A token state service whose {@code consumeToken} is a genuinely atomic claim, matching
   * {@code DefaultTokenStateService} (which arbitrates on {@code ConcurrentHashMap#remove})
   * and {@code JDBCTokenStateService} (which arbitrates on a primary-key DELETE). The
   * single-use guarantee rests on that atomicity, so a no-op stub would not test it.
   */
  private static class ConsumingTokenStateService implements TokenStateService {

    private final Map<String, Long> tokenIssueTimes = new ConcurrentHashMap<>();
    private final Map<String, Long> tokenExpirations = new ConcurrentHashMap<>();
    private final Map<String, TokenMetadata> tokenMetadata = new ConcurrentHashMap<>();
    private final AtomicInteger consumedCount = new AtomicInteger();

    int getConsumedCount() {
      return consumedCount.get();
    }

    boolean isEmpty() {
      return tokenExpirations.isEmpty() && tokenIssueTimes.isEmpty() && tokenMetadata.isEmpty();
    }

    @Override
    public boolean consumeToken(String tokenId) {
      // The removal from tokenExpirations is the arbiter: only one caller can observe
      // a non-null previous value, so only one caller claims the token.
      if (tokenExpirations.remove(tokenId) == null) {
        return false;
      }
      consumedCount.incrementAndGet();
      tokenIssueTimes.remove(tokenId);
      tokenMetadata.remove(tokenId);
      return true;
    }

    @Override
    public void init(GatewayConfig config, Map<String, String> options) throws ServiceLifecycleException {
    }

    @Override
    public void start() throws ServiceLifecycleException {
    }

    @Override
    public void stop() throws ServiceLifecycleException {
    }

    @Override
    public long getDefaultRenewInterval() {
      return TimeUnit.DAYS.toMillis(1);
    }

    @Override
    public long getDefaultMaxLifetimeDuration() {
      return TimeUnit.DAYS.toMillis(7);
    }

    @Override
    public void addToken(JWTToken token, long issueTime) {
      throw new UnsupportedOperationException("Passcode tokens are added by id in this test.");
    }

    @Override
    public void addToken(String tokenId, long issueTime, long expiration) {
      tokenExpirations.put(tokenId, expiration);
      tokenIssueTimes.put(tokenId, issueTime);
    }

    @Override
    public void addToken(String tokenId, long issueTime, long expiration, long maxLifetimeDuration) {
      addToken(tokenId, issueTime, expiration);
    }

    @Override
    public long getTokenIssueTime(String tokenId) throws UnknownTokenException {
      final Long issueTime = tokenIssueTimes.get(tokenId);
      if (issueTime == null) {
        throw new UnknownTokenException(tokenId);
      }
      return issueTime;
    }

    @Override
    public boolean isExpired(JWTToken token) throws UnknownTokenException {
      return getTokenExpiration(token) < System.currentTimeMillis();
    }

    @Override
    public void revokeToken(JWTToken token) throws UnknownTokenException {
      revokeToken(token.getClaim(JWTToken.KNOX_ID_CLAIM));
    }

    @Override
    public void revokeToken(String tokenId) throws UnknownTokenException {
      if (tokenExpirations.remove(tokenId) == null) {
        throw new UnknownTokenException(tokenId);
      }
      tokenIssueTimes.remove(tokenId);
      tokenMetadata.remove(tokenId);
    }

    @Override
    public long renewToken(JWTToken token) throws UnknownTokenException {
      return 0;
    }

    @Override
    public long renewToken(JWTToken token, long renewInterval) throws UnknownTokenException {
      return 0;
    }

    @Override
    public long renewToken(String tokenId) throws UnknownTokenException {
      return 0;
    }

    @Override
    public long renewToken(String tokenId, long renewInterval) throws UnknownTokenException {
      return 0;
    }

    @Override
    public long getTokenExpiration(JWT token) throws UnknownTokenException {
      return getTokenExpiration(token.getClaim(JWTToken.KNOX_ID_CLAIM));
    }

    @Override
    public long getTokenExpiration(String tokenId) throws UnknownTokenException {
      final Long expiration = tokenExpirations.get(tokenId);
      if (expiration == null) {
        throw new UnknownTokenException(tokenId);
      }
      return expiration;
    }

    @Override
    public long getTokenExpiration(String tokenId, boolean validate) throws UnknownTokenException {
      return getTokenExpiration(tokenId);
    }

    @Override
    public void addMetadata(String tokenId, TokenMetadata metadata) {
      tokenMetadata.put(tokenId, metadata);
    }

    @Override
    public TokenMetadata getTokenMetadata(String tokenId) throws UnknownTokenException {
      final TokenMetadata metadata = tokenMetadata.get(tokenId);
      if (metadata == null) {
        throw new UnknownTokenException(tokenId);
      }
      return metadata;
    }

    @Override
    public Collection<KnoxToken> getAllTokens() {
      return Collections.emptyList();
    }

    @Override
    public Collection<KnoxToken> getTokens(String userName) {
      return Collections.emptyList();
    }

    @Override
    public Collection<KnoxToken> getDoAsTokens(String createdBy) {
      return Collections.emptyList();
    }
  }
}
