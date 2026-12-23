package com.app.api.policy.ratelimit;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * One named rate-limit policy: which paths it covers, how callers are keyed and the token-bucket shape.
 * Bound from {@code workflow.ratelimit.policies[n]}; rules are evaluated in order and the first match wins.
 */
public class RateLimitRule {

    private String name;
    /** Ant-style patterns matched against the path with the servlet context path removed. */
    private List<String> pathPatterns = new ArrayList<>();
    private RateLimitKeyType keyType = RateLimitKeyType.CLIENT_IP;
    /** Bucket capacity, which is also the allowed burst size. */
    private long capacity = 60;
    /** Tokens added every {@link #refillPeriod}. */
    private long refillTokens = 60;
    private Duration refillPeriod = Duration.ofMinutes(1);

    public RateLimitRule() {
    }

    public RateLimitRule(String name, List<String> pathPatterns, RateLimitKeyType keyType,
                         long capacity, long refillTokens, Duration refillPeriod) {
        this.name = name;
        this.pathPatterns = new ArrayList<>(pathPatterns);
        this.keyType = keyType;
        this.capacity = capacity;
        this.refillTokens = refillTokens;
        this.refillPeriod = refillPeriod;
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public List<String> getPathPatterns() { return pathPatterns; }
    public void setPathPatterns(List<String> pathPatterns) { this.pathPatterns = pathPatterns; }
    public RateLimitKeyType getKeyType() { return keyType; }
    public void setKeyType(RateLimitKeyType keyType) { this.keyType = keyType; }
    public long getCapacity() { return capacity; }
    public void setCapacity(long capacity) { this.capacity = capacity; }
    public long getRefillTokens() { return refillTokens; }
    public void setRefillTokens(long refillTokens) { this.refillTokens = refillTokens; }
    public Duration getRefillPeriod() { return refillPeriod; }
    public void setRefillPeriod(Duration refillPeriod) { this.refillPeriod = refillPeriod; }
}
