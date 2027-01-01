package com.app.api.policy.ratelimit;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * In-memory token-bucket {@link RateLimiter} using Bucket4j. Buckets live in a bounded, idle-expiring Caffeine
 * cache keyed by policy and caller key. State is per instance; use a distributed Bucket4j backend (for example
 * Redis) behind the same interface when running several API instances.
 */
public class Bucket4jRateLimiter implements RateLimiter {

    private final RateLimitPolicyResolver resolver;
    private final Cache<String, Bucket> buckets;

    public Bucket4jRateLimiter(RateLimitPolicyResolver resolver, long maxTrackedKeys, Duration idleEviction) {
        this.resolver = resolver;
        this.buckets = Caffeine.newBuilder()
                .maximumSize(maxTrackedKeys)
                .expireAfterAccess(idleEviction.toMillis(), TimeUnit.MILLISECONDS)
                .build();
    }

    @Override
    public RateLimitDecision tryConsume(String policyName, String key) {
        Optional<RateLimitRule> rule = resolver.findByName(policyName);
        if (rule.isEmpty()) {
            return RateLimitDecision.permit();
        }
        Bucket bucket = buckets.get(policyName + '\u0000' + key, k -> newBucket(rule.get()));
        ConsumptionProbe probe = bucket.tryConsumeAndReturnRemaining(1);
        if (probe.isConsumed()) {
            return RateLimitDecision.permit();
        }
        long seconds = (probe.getNanosToWaitForRefill() + 999_999_999L) / 1_000_000_000L;
        return RateLimitDecision.deny(seconds);
    }

    private static Bucket newBucket(RateLimitRule rule) {
        return Bucket.builder()
                .addLimit(limit -> limit.capacity(rule.getCapacity())
                        .refillGreedy(rule.getRefillTokens(), rule.getRefillPeriod()))
                .build();
    }
}
