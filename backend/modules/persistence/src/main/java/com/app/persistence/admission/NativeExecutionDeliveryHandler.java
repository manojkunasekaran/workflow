package com.app.persistence.admission;

import com.app.common.model.dispatch.DispatchPublishPort.Envelope;
import com.app.common.model.dispatch.NativeDispatchDeliveryPort;
import com.app.crypto.payload.ClassifiedPayloadProtection;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Actual deterministic durable worker composition, deliberately not a Spring bean.
 * Managed mounted key scope is checked before the actual claim; missing local key
 * inventory or preparation halts before claim. Never call the legacy workflow engine or retry an uncertain effect.
 */
final class NativeExecutionDeliveryHandler implements NativeDispatchDeliveryPort {
    private final NativeExecutionClaimStore store;
    private final Optional<ClassifiedPayloadProtection> protection;
    private final Duration retention;
    private final String owner;
    NativeExecutionDeliveryHandler(NativeExecutionClaimStore store,Optional<ClassifiedPayloadProtection> protection,
                                   Duration retention,String owner) {
        this.store=Objects.requireNonNull(store);
        this.protection=Objects.requireNonNull(protection);
        if(retention==null || retention.compareTo(Duration.ofSeconds(1))<0 || retention.compareTo(Duration.ofHours(24))>0
                || owner==null || !owner.matches("[A-Za-z0-9_-]{1,128}"))throw new IllegalArgumentException("Invalid native delivery configuration");
        this.retention=retention; this.owner=owner;
    }

    @Override public Disposition onDelivery(Envelope envelope) {
        if(envelope==null || protection.filter(ClassifiedPayloadProtection::hasOpenMountedNativeProvider).isEmpty() || !store.deliveryPrepared())return Disposition.STOP_UNACKNOWLEDGED;
        try {
            var payloadProtection=protection.orElseThrow();
            var claim=store.claimForDelivery(envelope,owner,payloadProtection,null);
            if(claim instanceof NativeExecutionClaimStore.AwaitingPublisher awaiting) {
                if(!awaitConfirmed(envelope,awaiting))return Disposition.STOP_UNACKNOWLEDGED;
                claim=store.claimForDelivery(envelope,owner,payloadProtection,awaiting);
                // Do not fall through to duplicate handling after a failed bound handoff.
                if(!(claim instanceof NativeExecutionClaimStore.Claimed))return Disposition.STOP_UNACKNOWLEDGED;
            }
            if(!(claim instanceof NativeExecutionClaimStore.Claimed claimed)) {
                return store.verifiesCompletedDuplicate(envelope)
                        ? Disposition.ACK_CONFIRMED_TERMINAL : Disposition.STOP_UNACKNOWLEDGED;
            }
            // Do not attempt duplicate classification after ambiguous completion in this invocation.
            return store.complete(claimed.lease(),payloadProtection,retention)==NativeExecutionClaimStore.CompletionOutcome.COMPLETED
                    ? Disposition.ACK_CONFIRMED_TERMINAL : Disposition.STOP_UNACKNOWLEDGED;
        } catch(RuntimeException unavailable) {
            return Disposition.STOP_UNACKNOWLEDGED;
        }
    }

    private boolean awaitConfirmed(Envelope envelope,NativeExecutionClaimStore.AwaitingPublisher awaiting) {
        long started=System.nanoTime();
        long budget=store.publisherHandoffRemainingNanos(awaiting);
        long pause=TimeUnit.MILLISECONDS.toNanos(25);
        while(!Thread.currentThread().isInterrupted()) {
            long remaining=budget-(System.nanoTime()-started);
            if(remaining<=0)return false;
            // The existing dedicated delivery stays unacknowledged. Never repull, nack,
            // retry effects or hold a Mongo session while waiting for this same publish.
            try { TimeUnit.NANOSECONDS.sleep(Math.min(pause,remaining)); }
            catch(InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
            remaining=budget-(System.nanoTime()-started);
            if(remaining<=0)return false;
            long maxReadMillis=Math.max(1,Math.min(1_000,TimeUnit.NANOSECONDS.toMillis(remaining)));
            var state=store.checkPublisherHandoff(envelope,awaiting,maxReadMillis);
            if(Thread.currentThread().isInterrupted() || System.nanoTime()-started>=budget)return false;
            if(state==NativeExecutionClaimStore.HandoffState.SENT)return true;
            if(state!=NativeExecutionClaimStore.HandoffState.PUBLISHING)return false;
            pause=Math.min(pause*2,TimeUnit.SECONDS.toNanos(1));
        }
        return false;
    }
}
