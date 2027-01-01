package com.app.api.policy.ratelimit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InMemoryLoginAttemptTrackerTest {

    private static final String USER = "Alice@Example.com";

    private MutableClock clock;
    private InMemoryLoginAttemptTracker tracker;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        LoginAttemptProperties properties = new LoginAttemptProperties();
        properties.setMaxFailures(3);
        properties.setBaseLockDuration(Duration.ofMinutes(15));
        properties.setMaxLockDuration(Duration.ofMinutes(60));
        tracker = new InMemoryLoginAttemptTracker(properties, clock);
    }

    private void failTimes(int times) {
        for (int i = 0; i < times; i++) {
            tracker.recordFailure(USER);
        }
    }

    @Test
    void locksAfterMaxConsecutiveFailures() {
        failTimes(2);
        assertFalse(tracker.isLocked(USER));

        tracker.recordFailure(USER);

        assertTrue(tracker.isLocked(USER));
        assertEquals(Duration.ofMinutes(15), tracker.remainingLockout(USER));
    }

    @Test
    void identifiersAreNormalisedSoCaseAndSpacingDoNotBypassTheLock() {
        failTimes(3);

        assertTrue(tracker.isLocked("  alice@example.com "));
    }

    @Test
    void unlocksAfterTheLockDuration() {
        failTimes(3);

        clock.advance(Duration.ofMinutes(14));
        assertTrue(tracker.isLocked(USER));

        clock.advance(Duration.ofMinutes(1));
        assertFalse(tracker.isLocked(USER));
        assertEquals(Duration.ZERO, tracker.remainingLockout(USER));
    }

    @Test
    void lockDurationDoublesOnEachLaterLockAndIsCapped() {
        failTimes(3);
        clock.advance(Duration.ofMinutes(15));

        tracker.recordFailure(USER);
        assertEquals(Duration.ofMinutes(30), tracker.remainingLockout(USER));

        clock.advance(Duration.ofMinutes(30));
        tracker.recordFailure(USER);
        assertEquals(Duration.ofMinutes(60), tracker.remainingLockout(USER));

        clock.advance(Duration.ofMinutes(60));
        tracker.recordFailure(USER);
        assertEquals(Duration.ofMinutes(60), tracker.remainingLockout(USER), "capped at maxLockDuration");
    }

    @Test
    void failuresWhileLockedDoNotExtendTheLock() {
        failTimes(3);
        clock.advance(Duration.ofMinutes(5));

        tracker.recordFailure(USER);

        assertEquals(Duration.ofMinutes(10), tracker.remainingLockout(USER));
    }

    @Test
    void successClearsFailureAndLockState() {
        failTimes(2);
        tracker.recordSuccess(USER);
        failTimes(2);
        assertFalse(tracker.isLocked(USER), "failure count was reset by the success");

        tracker.recordFailure(USER);
        assertTrue(tracker.isLocked(USER));

        tracker.recordSuccess(USER);
        assertFalse(tracker.isLocked(USER));
    }

    @Test
    void differentIdentifiersAreIndependent() {
        failTimes(3);

        assertFalse(tracker.isLocked("bob@example.com"));
    }

    /** A Clock whose time is set by the test, so no test sleeps. */
    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
