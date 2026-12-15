package com.app.api.policy.ratelimit;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Configuration for credential-login lockout ({@code workflow.auth.lockout.*}).
 *
 * <p>After {@code maxFailures} consecutive failures an identifier is locked for {@code baseLockDuration}. Each later
 * lock doubles the duration, capped at {@code maxLockDuration}. {@code maxTrackedIdentifiers} bounds memory.
 */
@ConfigurationProperties(prefix = "workflow.auth.lockout")
public class LoginAttemptProperties {

    private int maxFailures = 5;
    private Duration baseLockDuration = Duration.ofMinutes(15);
    private Duration maxLockDuration = Duration.ofHours(24);
    private long maxTrackedIdentifiers = 100_000;

    public int getMaxFailures() { return maxFailures; }
    public void setMaxFailures(int maxFailures) { this.maxFailures = maxFailures; }
    public Duration getBaseLockDuration() { return baseLockDuration; }
    public void setBaseLockDuration(Duration baseLockDuration) { this.baseLockDuration = baseLockDuration; }
    public Duration getMaxLockDuration() { return maxLockDuration; }
    public void setMaxLockDuration(Duration maxLockDuration) { this.maxLockDuration = maxLockDuration; }
    public long getMaxTrackedIdentifiers() { return maxTrackedIdentifiers; }
    public void setMaxTrackedIdentifiers(long maxTrackedIdentifiers) { this.maxTrackedIdentifiers = maxTrackedIdentifiers; }
}
