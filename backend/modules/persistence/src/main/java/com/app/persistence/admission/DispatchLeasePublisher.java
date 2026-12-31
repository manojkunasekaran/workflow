package com.app.persistence.admission;

import com.app.common.model.dispatch.DispatchPublishPort;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;

/** Dormant one-attempt coordinator. No automatic retry, scheduling or bean registration. */
final class DispatchLeasePublisher {
    private final DispatchOutboxStore store;
    private final DispatchPublishPort sender;
    private final Clock clock;
    DispatchLeasePublisher(DispatchOutboxStore store, DispatchPublishPort sender, Clock clock) {
        this.store=Objects.requireNonNull(store);
        this.sender=Objects.requireNonNull(sender);
        this.clock=Objects.requireNonNull(clock);
    }
    enum Outcome { SENT, BLOCKED, STALE_OR_UNCERTAIN }

    Outcome publish(DispatchOutboxStore.Lease lease, Duration confirmWait) {
        Objects.requireNonNull(lease);
        if (confirmWait==null || confirmWait.compareTo(Duration.ofMillis(1))<0
                || confirmWait.compareTo(Duration.ofSeconds(30))>0) throw new IllegalArgumentException("Invalid confirm wait");
        try {
            if (Duration.between(clock.instant(),lease.expiresAt()).compareTo(confirmWait.plusSeconds(1))<=0
                    || !store.beginPublish(lease)) return Outcome.STALE_OR_UNCERTAIN;
            if (Duration.between(clock.instant(),lease.expiresAt()).compareTo(confirmWait.plusSeconds(1))<=0) {
                return store.recordFailure(lease,DispatchOutboxStore.Failure.BROKER_UNAVAILABLE)
                        ? Outcome.BLOCKED : Outcome.STALE_OR_UNCERTAIN;
            }
            var intent=lease.intent();
            var envelope=new DispatchPublishPort.Envelope(1,intent.executionId(),intent.generation(),
                    intent.executionId()+":"+intent.generation());
            DispatchPublishPort.Result result;
            try { result=Objects.requireNonNull(sender.publish(envelope,confirmWait)); }
            catch(RuntimeException failure) { result=DispatchPublishPort.Result.AMBIGUOUS; }
            if (result==DispatchPublishPort.Result.ROUTED)
                return store.markRouted(lease)?Outcome.SENT:Outcome.STALE_OR_UNCERTAIN;
            var failure=switch(result) {
                case NACK -> DispatchOutboxStore.Failure.NACK;
                case UNROUTABLE -> DispatchOutboxStore.Failure.UNROUTABLE;
                case UNAVAILABLE -> DispatchOutboxStore.Failure.BROKER_UNAVAILABLE;
                default -> DispatchOutboxStore.Failure.AMBIGUOUS_CONFIRM;
            };
            return store.recordFailure(lease,failure)?Outcome.BLOCKED:Outcome.STALE_OR_UNCERTAIN;
        } catch(DispatchOutboxStore.Unavailable failure) {
            // May have changed durable state; never retry on this ambiguous response.
            return Outcome.STALE_OR_UNCERTAIN;
        }
    }
}
