package com.app.api.policy.ratelimit;

import org.springframework.util.AntPathMatcher;

import java.time.Duration;
import java.util.Optional;

/**
 * Properties-backed resolver. Path lookups use the first rule (in configured order) with a matching pattern.
 * {@code ip-global} is found only by name, never by path, because the filter consumes it for every request.
 */
public class PropertiesRateLimitPolicyResolver implements RateLimitPolicyResolver {

    private final RateLimitProperties properties;
    private final AntPathMatcher matcher = new AntPathMatcher();

    public PropertiesRateLimitPolicyResolver(RateLimitProperties properties) {
        this.properties = properties;
        if (properties.isIpGlobalEnabled()) {
            validateIpGlobal(properties.getIpGlobal());
        }
    }

    @Override
    public Optional<RateLimitRule> resolveForPath(String path) {
        for (RateLimitRule rule : properties.getPolicies()) {
            for (String pattern : rule.getPathPatterns()) {
                if (matcher.match(pattern, path)) {
                    return Optional.of(rule);
                }
            }
        }
        return Optional.empty();
    }

    @Override
    public Optional<RateLimitRule> findByName(String policyName) {
        if (RateLimitProperties.IP_GLOBAL_POLICY.equals(policyName)) {
            return properties.isIpGlobalEnabled() ? Optional.of(properties.getIpGlobal()) : Optional.empty();
        }
        return properties.getPolicies().stream()
                .filter(rule -> rule.getName() != null && rule.getName().equals(policyName))
                .findFirst();
    }

    /** Fails at startup instead of returning a 500 on the first request, which Bucket4j would otherwise do. */
    private static void validateIpGlobal(RateLimitRule rule) {
        Duration period = rule == null ? null : rule.getRefillPeriod();
        if (rule == null || rule.getCapacity() < 1 || rule.getRefillTokens() < 1
                || period == null || period.isNegative() || period.isZero()) {
            throw new IllegalArgumentException("workflow.ratelimit.ip-global needs capacity, refill-tokens and "
                    + "refill-period above zero while ip-global-enabled is true");
        }
    }
}
