package com.app.api.policy.ratelimit;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RateLimitFilterTest {

    /** Stub limiter: answers with the fallback decision unless a policy is overridden, and records each call. */
    private static final class StubLimiter implements RateLimiter {
        private final RateLimitDecision fallback;
        private final Map<String, RateLimitDecision> overrides = new HashMap<>();
        final List<String> calls = new ArrayList<>();

        StubLimiter(RateLimitDecision fallback) {
            this.fallback = fallback;
        }

        StubLimiter denying(String policyName, long retryAfterSeconds) {
            overrides.put(policyName, RateLimitDecision.deny(retryAfterSeconds));
            return this;
        }

        @Override
        public RateLimitDecision tryConsume(String policyName, String key) {
            calls.add(policyName + "|" + key);
            return overrides.getOrDefault(policyName, fallback);
        }
    }

    private static RateLimitFilter filter(RateLimiter limiter) {
        return filter(new RateLimitProperties(), limiter);
    }

    private static RateLimitFilter filter(RateLimitProperties properties, RateLimiter limiter) {
        return new RateLimitFilter(properties, new PropertiesRateLimitPolicyResolver(properties), limiter,
                new ObjectMapper(), null);
    }

    /** Properties whose ip-global ceiling holds {@code capacity} requests per hour, so a test can exhaust it. */
    private static RateLimitProperties propertiesWithIpGlobalCapacity(long capacity) {
        RateLimitProperties properties = new RateLimitProperties();
        properties.setIpGlobal(new RateLimitRule(RateLimitProperties.IP_GLOBAL_POLICY, List.of("/**"),
                RateLimitKeyType.CLIENT_IP, capacity, capacity, Duration.ofHours(1)));
        return properties;
    }

    private static MockHttpServletRequest request(String method, String uri) {
        return new MockHttpServletRequest(method, uri);
    }

    private static MockHttpServletResponse send(RateLimitFilter filter, MockHttpServletRequest request)
            throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response;
    }

    @Test
    void allowedRequestReachesTheChainAfterIpGlobalAndPathPolicy() throws Exception {
        StubLimiter limiter = new StubLimiter(RateLimitDecision.permit());
        MockHttpServletRequest request = request("POST", "/auth/demo/sign-in");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter(limiter).doFilter(request, response, chain);

        assertNotNull(chain.getRequest());
        assertEquals(200, response.getStatus());
        assertEquals(List.of("ip-global|127.0.0.1", "sign-in|127.0.0.1"), limiter.calls);
    }

    @Test
    void deniedPathPolicyGets429WithRetryAfterAndProblemBody() throws Exception {
        StubLimiter limiter = new StubLimiter(RateLimitDecision.permit()).denying("sign-in", 7);
        MockHttpServletRequest request = request("POST", "/auth/sign-in");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter(limiter).doFilter(request, response, chain);

        assertNull(chain.getRequest(), "a denied request must not reach the chain");
        assertEquals(429, response.getStatus());
        assertEquals("7", response.getHeader("Retry-After"));
        assertTrue(response.getContentType().startsWith("application/problem+json"));
        response.getWriter().flush();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertTrue(body.contains("Too Many Requests"), body);
    }

    @Test
    void ipGlobalIsConsumedBeforeThePathPolicy() throws Exception {
        StubLimiter limiter = new StubLimiter(RateLimitDecision.permit());
        MockHttpServletRequest request = request("POST", "/webhook-events/abc/x");
        request.addHeader("X-Real-IP", "203.0.113.9");

        filter(limiter).doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        assertEquals(List.of("ip-global|203.0.113.9", "webhook|203.0.113.9|abc"), limiter.calls);
    }

    @Test
    void ipGlobalDenialGives429EvenWhenThePathPolicyWouldAllow() throws Exception {
        StubLimiter limiter = new StubLimiter(RateLimitDecision.permit()).denying("ip-global", 9);
        MockHttpServletRequest request = request("GET", "/workflows");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter(limiter).doFilter(request, response, chain);

        assertNull(chain.getRequest());
        assertEquals(429, response.getStatus());
        assertEquals("9", response.getHeader("Retry-After"));
        assertEquals(List.of("ip-global|127.0.0.1"), limiter.calls, "the path policy must not be consulted");
    }

    @Test
    void ipGlobalAppliesToPathsWithNoPathPolicy() throws Exception {
        RateLimitProperties properties = new RateLimitProperties();
        properties.setPolicies(List.of());
        StubLimiter limiter = new StubLimiter(RateLimitDecision.permit()).denying("ip-global", 4);

        MockHttpServletResponse response = send(filter(properties, limiter), request("GET", "/anything"));

        assertEquals(429, response.getStatus());
        assertEquals(List.of("ip-global|127.0.0.1"), limiter.calls);
    }

    @Test
    void disabledIpGlobalIsNotConsumed() throws Exception {
        RateLimitProperties properties = new RateLimitProperties();
        properties.setIpGlobalEnabled(false);
        StubLimiter limiter = new StubLimiter(RateLimitDecision.permit());

        filter(properties, limiter).doFilter(request("GET", "/workflows"), new MockHttpServletResponse(),
                new MockFilterChain());

        assertEquals(List.of("api|ip:127.0.0.1"), limiter.calls);
    }

    @Test
    void optionsRequestsAreNotLimited() throws Exception {
        StubLimiter limiter = new StubLimiter(RateLimitDecision.deny(1));
        MockFilterChain chain = new MockFilterChain();

        filter(limiter).doFilter(request("OPTIONS", "/auth/sign-in"), new MockHttpServletResponse(), chain);

        assertNotNull(chain.getRequest());
        assertTrue(limiter.calls.isEmpty());
    }

    @Test
    void actuatorPathsAreNotLimited() throws Exception {
        StubLimiter limiter = new StubLimiter(RateLimitDecision.deny(1));
        MockFilterChain chain = new MockFilterChain();

        filter(limiter).doFilter(request("GET", "/actuator/health"), new MockHttpServletResponse(), chain);

        assertNotNull(chain.getRequest());
        assertTrue(limiter.calls.isEmpty());
    }

    @Test
    void pathsThatOnlyStartWithActuatorAreStillLimited() throws Exception {
        StubLimiter limiter = new StubLimiter(RateLimitDecision.permit());

        filter(limiter).doFilter(request("GET", "/actuatorish"), new MockHttpServletResponse(), new MockFilterChain());

        assertEquals(List.of("ip-global|127.0.0.1", "api|ip:127.0.0.1"), limiter.calls);
    }

    @Test
    void contextPathIsStrippedBeforePolicyMatching() throws Exception {
        StubLimiter limiter = new StubLimiter(RateLimitDecision.permit());
        MockHttpServletRequest request = request("POST", "/rest/auth/demo/sign-in");
        request.setContextPath("/rest");

        filter(limiter).doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        assertEquals(List.of("ip-global|127.0.0.1", "sign-in|127.0.0.1"), limiter.calls);
    }

    @Test
    void webhookKeyIsClientIpPlusResourceSegment() throws Exception {
        StubLimiter limiter = new StubLimiter(RateLimitDecision.permit());
        MockHttpServletRequest request = request("POST", "/webhook-events/abc/x");
        request.addHeader("X-Real-IP", "203.0.113.9");

        filter(limiter).doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        assertTrue(limiter.calls.contains("webhook|203.0.113.9|abc"), limiter.calls.toString());
    }

    @Test
    void sessionKeyIsHashedAndNeverContainsTheRawCookieValue() throws Exception {
        StubLimiter limiter = new StubLimiter(RateLimitDecision.permit());
        String rawCookie = com.app.api.service.auth.AuthTokens.newToken();
        MockHttpServletRequest request = request("GET", "/workflows");
        request.setCookies(new Cookie("workflow", rawCookie));
        RateLimitFilter filter = filter(limiter);

        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());
        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        List<String> apiKeys = limiter.calls.stream().filter(call -> call.startsWith("api|")).toList();
        assertEquals(2, apiKeys.size());
        assertTrue(apiKeys.get(0).startsWith("api|s:"), apiKeys.get(0));
        assertFalse(apiKeys.get(0).contains(rawCookie), "the raw cookie must never be used as a key");
        assertEquals(apiKeys.get(0), apiKeys.get(1), "the same cookie gives the same key");
        assertTrue(limiter.calls.contains("ip-global|127.0.0.1"), "ip-global is keyed by IP only");
    }

    @Test
    void rateLimitRegistrationUsesAuthCookieNameAndAmbiguousOrMalformedCookiesUseIp() throws Exception {
        var auth = new com.app.api.config.AuthProperties();
        var properties = new RateLimitProperties();
        var limiter = new StubLimiter(RateLimitDecision.permit());
        var meters = new org.springframework.beans.factory.support.StaticListableBeanFactory()
                .getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class);
        var filter = new RateLimitConfig().rateLimitFilter(properties,
                new PropertiesRateLimitPolicyResolver(properties), limiter, new ObjectMapper(), meters, auth).getFilter();
        String secureName = auth.getSessionCookieName();
        String token = com.app.api.service.auth.AuthTokens.newToken();
        var valid = request("GET", "/workflows");
        valid.setCookies(new Cookie(secureName, token));
        send(filter, valid);
        assertTrue(limiter.calls.contains("api|s:" + com.app.api.service.auth.AuthTokens.sha256Hex(token)));
        for (Cookie[] values : List.of(
                new Cookie[]{new Cookie("workflow", token)},
                new Cookie[]{new Cookie(secureName, "invalid")},
                new Cookie[]{new Cookie(secureName, token), new Cookie(secureName, token)})) {
            var invalid = request("GET", "/workflows");
            invalid.setCookies(values);
            limiter.calls.clear();
            send(filter, invalid);
            assertEquals(List.of("ip-global|127.0.0.1", "api|ip:127.0.0.1"), limiter.calls);
        }
    }

    @Test
    void rotatingSessionCookiesFromOneIpStillHitsIpGlobal() throws Exception {
        RateLimitProperties properties = propertiesWithIpGlobalCapacity(3);
        RateLimiter limiter = new Bucket4jRateLimiter(new PropertiesRateLimitPolicyResolver(properties), 1000,
                Duration.ofMinutes(5));
        RateLimitFilter filter = filter(properties, limiter);

        for (int i = 0; i < 3; i++) {
            MockHttpServletRequest request = request("GET", "/workflows");
            request.addHeader("X-Real-IP", "203.0.113.9");
            request.setCookies(new Cookie("workflow", com.app.api.service.auth.AuthTokens.newToken()));
            assertEquals(200, send(filter, request).getStatus(), "request " + (i + 1) + " is within the ceiling");
        }

        MockHttpServletRequest fourth = request("GET", "/workflows");
        fourth.addHeader("X-Real-IP", "203.0.113.9");
        fourth.setCookies(new Cookie("workflow", com.app.api.service.auth.AuthTokens.newToken()));
        assertEquals(429, send(filter, fourth).getStatus());
    }

    @Test
    void rotatingWebhookResourceIdsFromOneIpStillHitsIpGlobal() throws Exception {
        RateLimitProperties properties = propertiesWithIpGlobalCapacity(3);
        RateLimiter limiter = new Bucket4jRateLimiter(new PropertiesRateLimitPolicyResolver(properties), 1000,
                Duration.ofMinutes(5));
        RateLimitFilter filter = filter(properties, limiter);

        for (int i = 0; i < 3; i++) {
            MockHttpServletRequest request = request("POST", "/webhook-events/id-" + i + "/x");
            request.addHeader("X-Real-IP", "203.0.113.9");
            assertEquals(200, send(filter, request).getStatus(), "request " + (i + 1) + " is within the ceiling");
        }

        MockHttpServletRequest fourth = request("POST", "/webhook-events/id-4/x");
        fourth.addHeader("X-Real-IP", "203.0.113.9");
        assertEquals(429, send(filter, fourth).getStatus());
    }

    @Test
    void nullKeyTypeFallsBackToClientIp() {
        RateLimitRule rule = new RateLimitRule("custom", List.of("/**"), null, 1, 1, Duration.ofMinutes(1));
        MockHttpServletRequest request = request("GET", "/workflows");
        request.addHeader("X-Real-IP", "203.0.113.9");

        String key = filter(new StubLimiter(RateLimitDecision.permit())).buildKey(rule, request, "/workflows");

        assertEquals("203.0.113.9", key);
    }

    @Test
    void resourceSegmentReturnsTheFirstSegmentAfterThePolicyPrefix() {
        assertEquals("abc", RateLimitFilter.resourceSegment("/webhook-events/abc/x"));
        assertEquals("", RateLimitFilter.resourceSegment("/webhooks"));
    }

    @Test
    void shouldNotFilterSkipsOptionsAndActuatorOnly() {
        RateLimitFilter filter = filter(new StubLimiter(RateLimitDecision.permit()));

        assertTrue(filter.shouldNotFilter(request("OPTIONS", "/workflows")));
        assertTrue(filter.shouldNotFilter(request("GET", "/actuator/info")));
        assertFalse(filter.shouldNotFilter(request("GET", "/workflows")));
    }
}
