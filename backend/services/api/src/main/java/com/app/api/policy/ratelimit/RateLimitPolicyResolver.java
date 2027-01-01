package com.app.api.policy.ratelimit;

import java.util.Optional;

/**
 * Looks up the rate-limit rule for a request path. The default implementation is backed by
 * {@link RateLimitProperties}; a later implementation can read per-organization limits from organization
 * settings without changing the filter or the limiter.
 */
public interface RateLimitPolicyResolver {

    /** @param path request path with the servlet context path already removed */
    Optional<RateLimitRule> resolveForPath(String path);

    Optional<RateLimitRule> findByName(String policyName);
}
