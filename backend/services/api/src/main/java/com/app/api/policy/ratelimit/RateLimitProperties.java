package com.app.api.policy.ratelimit;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Configuration for the policy-layer rate limiter ({@code workflow.ratelimit.*}).
 *
 * <p>Defaults are safe for a single API instance behind Nginx. Overriding {@code policies} replaces the whole
 * default list. The {@code ip-global} ceiling is configured separately and is never part of {@code policies}.
 */
@ConfigurationProperties(prefix = "workflow.ratelimit")
public class RateLimitProperties {

    /**
     * Name of the per-IP ceiling. It is consumed first for every non-skipped request, whatever path policy matches,
     * so rotating session cookies or resource ids cannot bypass the limit.
     */
    public static final String IP_GLOBAL_POLICY = "ip-global";

    private boolean enabled = true;
    /**
     * Header carrying the real client address. Nginx sets {@code X-Real-IP} and the API port is not published,
     * so the header is trusted. If it is blank or absent the socket address is used. Do not expose the API
     * port directly while this is set, otherwise clients can spoof the header.
     */
    private String clientIpHeader = "X-Real-IP";
    /** Name of the session cookie used to key the {@code api} policy (the value is hashed, never logged). */
    private String sessionCookieName = "workflow";
    /** Upper bound on tracked buckets, so memory stays bounded under key-flooding. */
    private long maxTrackedKeys = 100_000;
    /** Buckets idle for this long are evicted (a fresh bucket starts full, so this only frees memory). */
    private Duration idleEviction = Duration.ofMinutes(30);
    /** Whether the per-IP ceiling runs. Set to false only where an upstream gateway already enforces it. */
    private boolean ipGlobalEnabled = true;
    /** Per-IP ceiling. Its key is always the client IP, and its name is always {@link #IP_GLOBAL_POLICY}. */
    private RateLimitRule ipGlobal = defaultIpGlobal();
    private List<RateLimitRule> policies = defaultPolicies();

    public static RateLimitRule defaultIpGlobal() {
        return new RateLimitRule(IP_GLOBAL_POLICY, List.of("/**"),
                RateLimitKeyType.CLIENT_IP, 3000, 3000, Duration.ofMinutes(1));
    }

    public static List<RateLimitRule> defaultPolicies() {
        List<RateLimitRule> rules = new ArrayList<>();
        rules.add(new RateLimitRule("sign-in",
                List.of("/auth/demo/sign-in", "/auth/sign-in", "/auth/callback"),
                RateLimitKeyType.CLIENT_IP, 10, 10, Duration.ofMinutes(1)));
        rules.add(new RateLimitRule("webhook",
                List.of("/webhook-events/**"),
                RateLimitKeyType.CLIENT_IP_AND_RESOURCE, 240, 120, Duration.ofMinutes(1)));
        // Anonymous external TEST link reads must be keyed only by client IP, never raw bearer or slug.
        rules.add(new RateLimitRule("test-share-landing", List.of("/forms/public/test-share/landing/**"),
                RateLimitKeyType.CLIENT_IP, 60, 60, Duration.ofMinutes(1)));
        // Review validation is deliberately narrower than general API requests (no provider spend).
        rules.add(new RateLimitRule("ai-proposal-validation", List.of("/workflows/*/ai-proposal-validation"),
                RateLimitKeyType.SESSION_OR_CLIENT_IP, 20, 20, Duration.ofMinutes(1)));
        rules.add(new RateLimitRule("api",
                List.of("/**"),
                RateLimitKeyType.SESSION_OR_CLIENT_IP, 600, 600, Duration.ofMinutes(1)));
        return rules;
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getClientIpHeader() { return clientIpHeader; }
    public void setClientIpHeader(String clientIpHeader) { this.clientIpHeader = clientIpHeader; }
    public String getSessionCookieName() { return sessionCookieName; }
    public void setSessionCookieName(String sessionCookieName) { this.sessionCookieName = sessionCookieName; }
    public long getMaxTrackedKeys() { return maxTrackedKeys; }
    public void setMaxTrackedKeys(long maxTrackedKeys) { this.maxTrackedKeys = maxTrackedKeys; }
    public Duration getIdleEviction() { return idleEviction; }
    public void setIdleEviction(Duration idleEviction) { this.idleEviction = idleEviction; }
    public boolean isIpGlobalEnabled() { return ipGlobalEnabled; }
    public void setIpGlobalEnabled(boolean ipGlobalEnabled) { this.ipGlobalEnabled = ipGlobalEnabled; }
    public RateLimitRule getIpGlobal() { return ipGlobal; }
    public void setIpGlobal(RateLimitRule ipGlobal) { this.ipGlobal = ipGlobal; }
    public List<RateLimitRule> getPolicies() { return policies; }
    public void setPolicies(List<RateLimitRule> policies) { this.policies = policies; }
}
