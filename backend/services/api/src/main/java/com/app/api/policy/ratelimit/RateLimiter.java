package com.app.api.policy.ratelimit;

/**
 * Port for rate limiting. Callers depend only on this interface, so the in-memory implementation can be
 * replaced by a distributed one (for example Bucket4j on Redis) without changing the filter.
 */
public interface RateLimiter {

    /**
     * Consumes one token from the bucket identified by {@code policyName} and {@code key}.
     *
     * @param policyName name of a configured policy; an unknown name is permitted (fail open)
     * @param key        caller identity for the policy (client IP, hashed session, ...); never a raw secret
     */
    RateLimitDecision tryConsume(String policyName, String key);
}
