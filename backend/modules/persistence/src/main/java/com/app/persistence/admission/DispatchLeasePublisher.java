package com.app.persistence.admission;

import com.app.common.model.dispatch.DispatchPublishPort;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;

/** Dormant one-attempt coordinator. No scan, automatic retry, root writes or default wiring. */
public final class DispatchLeasePublisher {
    private final DispatchOutboxStore store;
    private final DispatchPublishPort sender;
    private final Clock clock;

    public DispatchLeasePublisher(DispatchOutboxStore store, DispatchPublishPort sender, Clock trustedQaClock) {
        this.store = Objects.requireNonNull(store);
        this.sender = Objects.requireNonNull(sender);
        this.clock = Objects.requireNonNull(trustedQaClock);
    }

    public enum Outcome { SENT, RETAINED, STALE }
    public Outcome publish(DispatchOutboxStore.Lease lease, Duration confirmWait) {
        Objects.requireNonNull(lease);
        if (confirmWait == null || confirmWait.compareTo(Duration.ofMillis(1)) < 0
                || confirmWait.compareTo(Duration.ofSeconds(30)) > 0)
            throw new IllegalArgumentException("Invalid confirm wait");
        // Reserve a margin for fenced persistence; no send on expired or uncertain preflight.
        if (Duration.between(clock.instant(), lease.expiresAt()).compareTo(confirmWait.plusSeconds(1)) <= 0
                || !store.holdsLease(lease)
                || Duration.between(clock.instant(), lease.expiresAt()).compareTo(confirmWait.plusSeconds(1)) <= 0) return Outcome.STALE;
        var intent = lease.intent();
        var envelope = new DispatchPublishPort.Envelope(1, intent.executionId(), intent.wakeGeneration(),
                intent.executionId() + ":" + intent.wakeGeneration());
        DispatchPublishPort.Result evidence;
        try { evidence = Objects.requireNonNull(sender.publish(envelope, confirmWait)); }
        catch (RuntimeException error) { evidence = DispatchPublishPort.Result.AMBIGUOUS; }
        if (evidence == DispatchPublishPort.Result.ROUTED)
            return store.markSent(lease, DispatchOutboxStore.ConfirmEvidence.POSITIVE_ROUTED) ? Outcome.SENT : Outcome.STALE;
        var failure = switch (evidence) {
            case NACK -> DispatchOutboxStore.FailureReason.NACK;
            case UNROUTABLE -> DispatchOutboxStore.FailureReason.UNROUTABLE;
            case UNAVAILABLE -> DispatchOutboxStore.FailureReason.BROKER_UNAVAILABLE;
            default -> DispatchOutboxStore.FailureReason.AMBIGUOUS_CONFIRM;
        };
        return store.recordFailure(lease, failure) ? Outcome.RETAINED : Outcome.STALE;
    }
}
