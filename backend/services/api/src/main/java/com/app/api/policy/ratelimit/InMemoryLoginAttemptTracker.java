package com.app.api.policy.ratelimit;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Single-instance {@link LoginAttemptTracker}. State lives in a bounded Caffeine cache that expires entries after
 * {@code maxLockDuration} of inactivity, so a forgotten identifier is released no later than its longest possible lock.
 *
 * <p>Lock schedule: the first lock starts after {@code maxFailures} consecutive failures. After a lock expires, the
 * next single failure locks again with the doubled duration (capped). Failures made while locked do not extend the lock.
 * A success removes all state. Each state change is atomic per identifier via {@code ConcurrentMap.compute}.
 *
 * <p>This class never logs identifiers. Multi-instance deployments need a shared store behind the same interface.
 */
public class InMemoryLoginAttemptTracker implements LoginAttemptTracker {

    private final int maxFailures;
    private final Duration baseLockDuration;
    private final Duration maxLockDuration;
    private final Clock clock;
    private final Cache<String, State> states;

    public InMemoryLoginAttemptTracker(LoginAttemptProperties properties, Clock clock) {
        if (properties.getMaxFailures() < 1) {
            throw new IllegalArgumentException("workflow.auth.lockout.max-failures must be at least 1");
        }
        if (properties.getBaseLockDuration() == null || properties.getBaseLockDuration().isNegative()
                || properties.getBaseLockDuration().isZero()) {
            throw new IllegalArgumentException("workflow.auth.lockout.base-lock-duration must be positive");
        }
        if (properties.getMaxLockDuration() == null
                || properties.getMaxLockDuration().compareTo(properties.getBaseLockDuration()) < 0) {
            throw new IllegalArgumentException("workflow.auth.lockout.max-lock-duration must be >= base-lock-duration");
        }
        this.maxFailures = properties.getMaxFailures();
        this.baseLockDuration = properties.getBaseLockDuration();
        this.maxLockDuration = properties.getMaxLockDuration();
        this.clock = clock;
        this.states = Caffeine.newBuilder()
                .maximumSize(properties.getMaxTrackedIdentifiers())
                .expireAfterAccess(maxLockDuration.toMillis(), TimeUnit.MILLISECONDS)
                .build();
    }

    @Override
    public void recordFailure(String identifier) {
        String key = normalise(identifier);
        Instant now = clock.instant();
        states.asMap().compute(key, (k, current) -> afterFailure(current, now));
    }

    @Override
    public void recordSuccess(String identifier) {
        states.invalidate(normalise(identifier));
    }

    @Override
    public boolean isLocked(String identifier) {
        return !remainingLockout(identifier).isZero();
    }

    @Override
    public Duration remainingLockout(String identifier) {
        State state = states.getIfPresent(normalise(identifier));
        if (state == null || state.lockedUntil() == null) {
            return Duration.ZERO;
        }
        Duration remaining = Duration.between(clock.instant(), state.lockedUntil());
        return remaining.isNegative() ? Duration.ZERO : remaining;
    }

    private State afterFailure(State current, Instant now) {
        State state = current == null ? new State(0, 0, null) : current;
        if (state.lockedUntil() != null && now.isBefore(state.lockedUntil())) {
            return state;
        }
        // Before the first lock, count up to maxFailures. After a lock, one failure is enough to lock again.
        int threshold = state.lockLevel() == 0 ? maxFailures : 1;
        int failures = state.failures() + 1;
        if (failures < threshold) {
            return new State(failures, state.lockLevel(), null);
        }
        int level = state.lockLevel() + 1;
        return new State(0, level, now.plus(lockDurationForLevel(level)));
    }

    /** Level 1 gives the base duration; each later level doubles it, capped at the maximum. */
    private Duration lockDurationForLevel(int level) {
        Duration duration = baseLockDuration;
        for (int i = 1; i < level && duration.compareTo(maxLockDuration) < 0; i++) {
            duration = duration.multipliedBy(2);
        }
        return duration.compareTo(maxLockDuration) > 0 ? maxLockDuration : duration;
    }

    private static String normalise(String identifier) {
        if (identifier == null || identifier.isBlank()) {
            throw new IllegalArgumentException("identifier must not be blank");
        }
        return identifier.trim().toLowerCase(Locale.ROOT);
    }

    /** Immutable per-identifier state. {@code lockedUntil} is null when the identifier has never been locked or is unlocked. */
    private record State(int failures, int lockLevel, Instant lockedUntil) {
    }
}
