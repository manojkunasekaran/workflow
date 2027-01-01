package com.app.persistence.admission;

import com.app.common.model.dispatch.DispatchPublishPort.Envelope;
import com.app.common.model.dispatch.NativeDispatchDeliveryPort;
import com.app.crypto.payload.ClassifiedPayloadProtection;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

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
            var lease=store.claim(envelope,owner,protection.orElseThrow());
            if(lease.isEmpty()) {
                return store.verifiesCompletedDuplicate(envelope)
                        ? Disposition.ACK_CONFIRMED_TERMINAL : Disposition.STOP_UNACKNOWLEDGED;
            }
            // Do not attempt duplicate classification after ambiguous completion in this invocation.
            return store.complete(lease.orElseThrow(),protection.orElseThrow(),retention)==NativeExecutionClaimStore.CompletionOutcome.COMPLETED
                    ? Disposition.ACK_CONFIRMED_TERMINAL : Disposition.STOP_UNACKNOWLEDGED;
        } catch(RuntimeException unavailable) {
            return Disposition.STOP_UNACKNOWLEDGED;
        }
    }
}
