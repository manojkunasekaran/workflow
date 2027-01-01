package com.app.api.policy.ratelimit;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PropertiesRateLimitPolicyResolverTest {

    private static PropertiesRateLimitPolicyResolver defaultResolver() {
        return new PropertiesRateLimitPolicyResolver(new RateLimitProperties());
    }

    @Test
    void defaultPoliciesMatchSignInWebhookAndApiPaths() {
        PropertiesRateLimitPolicyResolver resolver = defaultResolver();

        assertEquals("sign-in", resolver.resolveForPath("/auth/demo/sign-in").orElseThrow().getName());
        assertEquals("webhook", resolver.resolveForPath("/webhook-events/abc/x").orElseThrow().getName());
        assertEquals("api", resolver.resolveForPath("/workflows").orElseThrow().getName());
        var review = resolver.resolveForPath("/workflows/wf-1/ai-proposal-validation").orElseThrow();
        assertEquals("ai-proposal-validation", review.getName());
        assertEquals(RateLimitKeyType.SESSION_OR_CLIENT_IP, review.getKeyType());
        assertEquals(20, review.getCapacity());
        assertEquals(20, review.getRefillTokens());
        assertEquals(Duration.ofMinutes(1), review.getRefillPeriod());
        var share = resolver.resolveForPath("/forms/public/test-share/landing/intake").orElseThrow();
        assertEquals("test-share-landing", share.getName());
        assertEquals(RateLimitKeyType.CLIENT_IP, share.getKeyType());
        assertEquals("api", resolver.resolveForPath("/forms/public/test-share").orElseThrow().getName());
        assertEquals("api", resolver.resolveForPath("/forms/public/test-share/submit").orElseThrow().getName());
    }

    @Test
    void firstMatchingRuleInConfiguredOrderWins() {
        RateLimitRule specific = new RateLimitRule("specific", List.of("/auth/**"),
                RateLimitKeyType.CLIENT_IP, 1, 1, Duration.ofMinutes(1));
        RateLimitRule catchAll = new RateLimitRule("catch-all", List.of("/**"),
                RateLimitKeyType.CLIENT_IP, 1, 1, Duration.ofMinutes(1));
        RateLimitProperties properties = new RateLimitProperties();
        properties.setPolicies(List.of(specific, catchAll));
        PropertiesRateLimitPolicyResolver resolver = new PropertiesRateLimitPolicyResolver(properties);

        assertEquals("specific", resolver.resolveForPath("/auth/sign-in").orElseThrow().getName());
        assertEquals("catch-all", resolver.resolveForPath("/workflows").orElseThrow().getName());
    }

    @Test
    void noMatchReturnsEmpty() {
        RateLimitRule only = new RateLimitRule("only", List.of("/auth/**"),
                RateLimitKeyType.CLIENT_IP, 1, 1, Duration.ofMinutes(1));
        RateLimitProperties properties = new RateLimitProperties();
        properties.setPolicies(List.of(only));

        assertFalse(new PropertiesRateLimitPolicyResolver(properties).resolveForPath("/workflows").isPresent());
    }

    @Test
    void findByNameReturnsRuleOrEmpty() {
        PropertiesRateLimitPolicyResolver resolver = defaultResolver();

        Optional<RateLimitRule> webhook = resolver.findByName("webhook");

        assertTrue(webhook.isPresent());
        assertEquals("webhook", webhook.get().getName());
        assertFalse(resolver.findByName("no-such-policy").isPresent());
    }

    @Test
    void ipGlobalIsFoundByNameWithItsDefaults() {
        RateLimitRule ipGlobal = defaultResolver().findByName("ip-global").orElseThrow();

        assertEquals("ip-global", ipGlobal.getName());
        assertEquals(RateLimitKeyType.CLIENT_IP, ipGlobal.getKeyType());
        assertEquals(3000, ipGlobal.getCapacity());
        assertEquals(3000, ipGlobal.getRefillTokens());
        assertEquals(Duration.ofMinutes(1), ipGlobal.getRefillPeriod());
    }

    @Test
    void ipGlobalIsNeverMatchedByPath() {
        assertEquals("api", defaultResolver().resolveForPath("/ip-global").orElseThrow().getName());
    }

    @Test
    void disabledIpGlobalIsNotFoundByName() {
        RateLimitProperties properties = new RateLimitProperties();
        properties.setIpGlobalEnabled(false);

        assertFalse(new PropertiesRateLimitPolicyResolver(properties).findByName("ip-global").isPresent());
    }

    @Test
    void ipGlobalWithZeroCapacityFailsAtStartup() {
        RateLimitProperties properties = new RateLimitProperties();
        properties.setIpGlobal(new RateLimitRule("ip-global", List.of("/**"),
                RateLimitKeyType.CLIENT_IP, 0, 0, Duration.ofMinutes(1)));

        assertThrows(IllegalArgumentException.class, () -> new PropertiesRateLimitPolicyResolver(properties));
    }
}
