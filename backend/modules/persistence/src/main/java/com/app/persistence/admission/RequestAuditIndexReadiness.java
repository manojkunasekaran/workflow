package com.app.persistence.admission;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Per-store, monotonic, fail-closed index verification lease. One bounded refresh
 * at a time; other request threads do not queue behind a Mongo DDL metadata call.
 * Never caches actor, authorization, session, resource or transaction outcomes.
 */
final class RequestAuditIndexReadiness {
    static final long TTL_NANOS = Duration.ofSeconds(60).toNanos();
    static final long FAILURE_COOLDOWN_NANOS = Duration.ofSeconds(5).toNanos();
    static final long MAX_REFRESH_NANOS = Duration.ofSeconds(12).toNanos();

    private sealed interface State permits Pending, Refreshing, Failed, Lease {}
    private record Pending() implements State {}
    private record Refreshing() implements State {}
    private record Failed(long checkedAt) implements State {}
    record Lease(long checkedAt) implements State {}

    private final AtomicReference<State> state = new AtomicReference<>(new Pending());
    private final LongSupplier monotonicNanos;

    RequestAuditIndexReadiness(LongSupplier monotonicNanos) {
        this.monotonicNanos = Objects.requireNonNull(monotonicNanos);
    }

    /** Returns only a currently fresh successful verification; null means do not write or disclose. */
    Lease acquire(Runnable verify) {
        Objects.requireNonNull(verify);
        long started = monotonicNanos.getAsLong();
        State observed = state.get();
        if (observed instanceof Lease lease && fresh(started, lease.checkedAt(), TTL_NANOS)) return lease;
        if (observed instanceof Refreshing
                || observed instanceof Failed failed && fresh(started, failed.checkedAt(), FAILURE_COOLDOWN_NANOS))
            return null;
        var refreshing = new Refreshing();
        // No lock, queue, spin or request herd. The CAS winner alone does the bounded metadata read.
        if (!state.compareAndSet(observed, refreshing)) return null;
        try {
            verify.run();
            long finished = monotonicNanos.getAsLong();
            if (!fresh(finished, started, MAX_REFRESH_NANOS)) {
                state.set(new Failed(finished));
                return null;
            }
            var lease = new Lease(finished);
            state.set(lease);
            return lease;
        } catch (RuntimeException unavailable) {
            state.set(new Failed(monotonicNanos.getAsLong()));
            return null;
        } finally {
            // Even an unexpected Error cannot strand the state as REFRESHING forever.
            state.compareAndSet(refreshing, new Failed(monotonicNanos.getAsLong()));
        }
    }

    boolean isCurrent(Lease lease) {
        return lease != null && state.get() == lease && fresh(monotonicNanos.getAsLong(), lease.checkedAt(), TTL_NANOS);
    }

    /** Failure of a data transaction invalidates only the same verification generation. */
    void invalidate(Lease lease) {
        if (lease != null) state.compareAndSet(lease, new Failed(monotonicNanos.getAsLong()));
    }

    private static boolean fresh(long now, long before, long limit) {
        long elapsed = now - before; // safe for monotonic wrap within these small duration bounds
        return elapsed >= 0 && elapsed < limit;
    }
}
