package com.app.persistence.admission;
import com.app.common.model.dispatch.DispatchPublishPort;
import java.time.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DispatchLeasePublisherTest {
    private static final Instant NOW=Instant.parse("2026-12-30T12:00:00Z");
    private static final DispatchOutboxStore.Lease LEASE = new DispatchOutboxStore.Lease(
        new DispatchOutboxStore.Intent("org","root",0),"publisher",1,1,NOW.plusSeconds(10));
    @Test void preflightCanConsumeBudget() {
        Clock c=mock(Clock.class);
        when(c.instant()).thenReturn(NOW,NOW.plusSeconds(8));
        DispatchOutboxStore store=mock(DispatchOutboxStore.class);
        when(store.holdsLease(LEASE)).thenReturn(true);
        DispatchPublishPort port=mock(DispatchPublishPort.class);
        assertEquals(DispatchLeasePublisher.Outcome.STALE,new DispatchLeasePublisher(store,port,c).publish(LEASE,Duration.ofSeconds(2)));
        verifyNoInteractions(port);
    }
    @Test void positiveButStaleMarkIsNotSent() {
        DispatchOutboxStore store=mock(DispatchOutboxStore.class);
        when(store.holdsLease(LEASE)).thenReturn(true);
        DispatchPublishPort port=mock(DispatchPublishPort.class);
        when(port.publish(any(),any())).thenReturn(DispatchPublishPort.Result.ROUTED);
        assertEquals(DispatchLeasePublisher.Outcome.STALE,new DispatchLeasePublisher(store,port,Clock.fixed(NOW,ZoneOffset.UTC)).publish(LEASE,Duration.ofSeconds(2)));
        verify(store).markSent(LEASE,DispatchOutboxStore.ConfirmEvidence.POSITIVE_ROUTED);
    }
    @Test void returnedNeverMarksSent() {
        DispatchOutboxStore store=mock(DispatchOutboxStore.class);
        when(store.holdsLease(LEASE)).thenReturn(true);
        when(store.recordFailure(LEASE,DispatchOutboxStore.FailureReason.UNROUTABLE)).thenReturn(true);
        DispatchPublishPort port=mock(DispatchPublishPort.class);
        when(port.publish(any(),any())).thenReturn(DispatchPublishPort.Result.UNROUTABLE);
        assertEquals(DispatchLeasePublisher.Outcome.RETAINED,new DispatchLeasePublisher(store,port,Clock.fixed(NOW,ZoneOffset.UTC)).publish(LEASE,Duration.ofSeconds(2)));
        verify(store,never()).markSent(any(),any());
    }
    @Test void nackAndAmbiguousNeverMarkSent() {
        for (var evidence : java.util.List.of(DispatchPublishPort.Result.NACK, DispatchPublishPort.Result.AMBIGUOUS)) {
            DispatchOutboxStore store=mock(DispatchOutboxStore.class);
            when(store.holdsLease(LEASE)).thenReturn(true);
            var reason=evidence==DispatchPublishPort.Result.NACK ? DispatchOutboxStore.FailureReason.NACK : DispatchOutboxStore.FailureReason.AMBIGUOUS_CONFIRM;
            when(store.recordFailure(LEASE,reason)).thenReturn(true);
            DispatchPublishPort port=mock(DispatchPublishPort.class);
            when(port.publish(any(),any())).thenReturn(evidence);
            assertEquals(DispatchLeasePublisher.Outcome.RETAINED,new DispatchLeasePublisher(store,port,Clock.fixed(NOW,ZoneOffset.UTC)).publish(LEASE,Duration.ofSeconds(2)));
            verify(store,never()).markSent(any(),any());
        }
    }
}
