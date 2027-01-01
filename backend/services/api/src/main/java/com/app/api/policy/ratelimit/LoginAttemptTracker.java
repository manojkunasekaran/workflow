package com.app.api.policy.ratelimit;

import java.time.Duration;

/**
 * Tracks failed credential logins per identifier and applies a progressive lockout. This is a building block for a
 * future credential login; no controller uses it yet. See {@code package-info.java} for how a login flow must use it.
 */
public interface LoginAttemptTracker {

    /** Records one failed attempt for the identifier and locks it when the failure threshold is reached. */
    void recordFailure(String identifier);

    /** Clears all failure and lockout state for the identifier after a successful login. */
    void recordSuccess(String identifier);

    boolean isLocked(String identifier);

    /** Time left on the current lock; {@link Duration#ZERO} when the identifier is not locked. */
    Duration remainingLockout(String identifier);
}
