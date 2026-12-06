package com.app.api.policy.ratelimit;

/**
 * Outcome of a rate-limit check.
 *
 * @param allowed           true when the request may proceed
 * @param retryAfterSeconds when denied, whole seconds (at least 1) until a token is available; 0 when allowed
 */
public record RateLimitDecision(boolean allowed, long retryAfterSeconds) {

    public static RateLimitDecision permit() {
        return new RateLimitDecision(true, 0);
    }

    public static RateLimitDecision deny(long retryAfterSeconds) {
        return new RateLimitDecision(false, Math.max(1, retryAfterSeconds));
    }
}
