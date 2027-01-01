package com.app.api.policy.ratelimit;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Bucket4jRateLimiterTest {

    private static Bucket4jRateLimiter limiterWithRule(long capacity) {
        RateLimitRule rule = new RateLimitRule("test", List.of("/**"), RateLimitKeyType.CLIENT_IP,
                capacity, capacity, Duration.ofHours(1));
        RateLimitProperties properties = new RateLimitProperties();
        properties.setPolicies(List.of(rule));
        return new Bucket4jRateLimiter(new PropertiesRateLimitPolicyResolver(properties), 1000, Duration.ofMinutes(5));
    }

    @Test
    void allowsCapacityRequestsThenDeniesWithRetryAfterAtLeastOneSecond() {
        Bucket4jRateLimiter limiter = limiterWithRule(3);

        for (int i = 0; i < 3; i++) {
            assertTrue(limiter.tryConsume("test", "client-a").allowed(), "request " + (i + 1) + " should pass");
        }
        RateLimitDecision denied = limiter.tryConsume("test", "client-a");

        assertFalse(denied.allowed());
        assertTrue(denied.retryAfterSeconds() >= 1, "retryAfterSeconds must be at least 1");
    }

    @Test
    void differentKeysHaveIndependentBuckets() {
        Bucket4jRateLimiter limiter = limiterWithRule(1);

        assertTrue(limiter.tryConsume("test", "client-a").allowed());
        assertFalse(limiter.tryConsume("test", "client-a").allowed());
        assertTrue(limiter.tryConsume("test", "client-b").allowed());
    }

    @Test
    void unknownPolicyIsPermitted() {
        Bucket4jRateLimiter limiter = limiterWithRule(1);

        RateLimitDecision decision = limiter.tryConsume("no-such-policy", "client-a");

        assertTrue(decision.allowed());
        assertEquals(0, decision.retryAfterSeconds());
    }

    @Test
    void ipGlobalPolicyIsResolvedByNameLikeAnyOtherPolicy() {
        RateLimitProperties properties = new RateLimitProperties();
        properties.setIpGlobal(new RateLimitRule(RateLimitProperties.IP_GLOBAL_POLICY, List.of("/**"),
                RateLimitKeyType.CLIENT_IP, 2, 2, Duration.ofHours(1)));
        Bucket4jRateLimiter limiter = new Bucket4jRateLimiter(new PropertiesRateLimitPolicyResolver(properties),
                1000, Duration.ofMinutes(5));

        assertTrue(limiter.tryConsume("ip-global", "client-a").allowed());
        assertTrue(limiter.tryConsume("ip-global", "client-a").allowed());
        assertFalse(limiter.tryConsume("ip-global", "client-a").allowed());
    }
}
