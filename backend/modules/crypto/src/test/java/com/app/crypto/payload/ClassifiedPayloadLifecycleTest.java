package com.app.crypto.payload;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.time.Instant;

import static com.app.crypto.payload.ClassifiedPayloadProtection.*;
import static com.app.crypto.payload.ClassifiedPayloadLifecycle.*;
import static org.junit.jupiter.api.Assertions.*;

class ClassifiedPayloadLifecycleTest {
    static final Instant NOW = Instant.parse("2026-12-31T03:00:00Z");
    static final Context CTX = new Context("org-1", ResourceKind.TASK_ATTEMPT, "task-1", 3,
            "payload-1", Classification.CLASSIFIED_WORKFLOW_DATA, Purpose.WORKFLOW_RECOVERY);
    static final RetentionLimits LIMITS = new RetentionLimits(Duration.ofDays(7), Duration.ofHours(1));
    static final KeyMetadata CURRENT = new KeyMetadata("org-1", Purpose.WORKFLOW_RECOVERY, "v1", KeyState.CURRENT, 2);

    private static Intent intent(Operation op) { return new Intent("actor-1", CTX, op, 5, 9, 2); }
    private static Grant grant(Operation op) { return new Grant("actor-1", CTX, op, NOW.plusSeconds(1), 5, false); }
    private static PayloadMetadata payload(PayloadState state) {
        return new PayloadMetadata(CTX, "v1", NOW.minusSeconds(60), NOW.plusSeconds(60), state, false, 9);
    }
    private static Decision decision(Operation op, PayloadMetadata p, KeyMetadata k) {
        return evaluate(intent(op), grant(op), p, k, LIMITS, NOW);
    }

    @Test void defaultsAndUnauthorizedExactContextDeny() {
        assertEquals(Decision.DENIED, evaluate(null, null, null, null, null, NOW));
        Context other = new Context("org-2", CTX.resourceKind(), CTX.resourceId(), CTX.resourceVersion(),
                CTX.payloadId(), CTX.classification(), CTX.purpose());
        PayloadMetadata p = payload(PayloadState.STORED);
        for (Grant g : new Grant[]{
                new Grant("actor-1", other, Operation.OPEN, NOW.plusSeconds(1), 5, false),
                new Grant("actor-2", CTX, Operation.OPEN, NOW.plusSeconds(1), 5, false),
                grant(Operation.SEAL),
                new Grant("actor-1", CTX, Operation.OPEN, NOW, 5, false),
                new Grant("actor-1", CTX, Operation.OPEN, NOW.plusSeconds(1), 5, true),
                new Grant("actor-1", CTX, Operation.OPEN, NOW.plusSeconds(1), 6, false)
        }) assertEquals(Decision.DENIED, evaluate(intent(Operation.OPEN), g, p, CURRENT, LIMITS, NOW));
    }

    @Test void rotationAllowsRetiredReadOnlyAndRevocationDeniesBoth() {
        PayloadMetadata pending = payload(PayloadState.PENDING_CAPTURE);
        PayloadMetadata stored = payload(PayloadState.STORED);
        assertEquals(Decision.ELIGIBLE_FOR_FENCED_OPERATION, decision(Operation.SEAL, pending, CURRENT));
        assertEquals(Decision.ELIGIBLE_FOR_FENCED_OPERATION, decision(Operation.OPEN, stored, CURRENT));
        KeyMetadata retired = new KeyMetadata("org-1", CTX.purpose(), "v1", KeyState.DECRYPT_ONLY, 2);
        assertEquals(Decision.DENIED, decision(Operation.SEAL, pending, retired));
        assertEquals(Decision.ELIGIBLE_FOR_FENCED_OPERATION, decision(Operation.OPEN, stored, retired));
        KeyMetadata revoked = new KeyMetadata("org-1", CTX.purpose(), "v1", KeyState.REVOKED, 2);
        assertEquals(Decision.DENIED, decision(Operation.OPEN, stored, revoked));
        assertEquals(Decision.DENIED, decision(Operation.SEAL, pending, revoked));
        assertEquals(Decision.DENIED, decision(Operation.SEAL, stored, CURRENT));
        assertEquals(Decision.DENIED, decision(Operation.OPEN, pending, CURRENT));
    }

    @Test void exactKeyScopeAndVersionsCannotBeSubstituted() {
        for (KeyMetadata k : new KeyMetadata[]{
                new KeyMetadata("org-2", CTX.purpose(), "v1", KeyState.CURRENT, 2),
                new KeyMetadata("org-1", Purpose.SHORT_LIVED_DIAGNOSTIC, "v1", KeyState.CURRENT, 2),
                new KeyMetadata("org-1", CTX.purpose(), "v2", KeyState.CURRENT, 2),
                new KeyMetadata("org-1", CTX.purpose(), "v1", KeyState.CURRENT, 3),
                null
        }) assertEquals(Decision.DENIED, decision(Operation.OPEN, payload(PayloadState.STORED), k));
        assertEquals(Decision.DENIED, evaluate(new Intent("actor-1", CTX, Operation.OPEN, 5, 10, 2),
                grant(Operation.OPEN), payload(PayloadState.STORED), CURRENT, LIMITS, NOW));
    }

    @Test void retentionExpiryIsExclusiveAndPurgeDoesNotNeedKey() {
        PayloadMetadata expired = new PayloadMetadata(CTX, "v1", NOW.minusSeconds(1), NOW,
                PayloadState.STORED, false, 9);
        assertEquals(Decision.DENIED, decision(Operation.OPEN, expired, CURRENT));
        assertEquals(Decision.ELIGIBLE_FOR_FENCED_OPERATION, decision(Operation.PURGE, expired, null));
        assertEquals(Decision.DENIED, decision(Operation.PURGE, payload(PayloadState.STORED), null));
        PayloadMetadata held = new PayloadMetadata(CTX, "v1", NOW.minusSeconds(1), NOW,
                PayloadState.STORED, true, 9);
        assertEquals(Decision.DENIED, decision(Operation.PURGE, held, null));
        assertEquals(Decision.DENIED, decision(Operation.OPEN, held, CURRENT));
        PayloadMetadata purged = new PayloadMetadata(CTX, "v1", NOW.minusSeconds(1), NOW,
                PayloadState.PURGED, false, 9);
        assertEquals(Decision.DENIED, decision(Operation.PURGE, purged, null));
        assertEquals(Decision.DENIED, decision(Operation.OPEN, purged, CURRENT));
    }

    @Test void retentionCeilingsFutureAndForbiddenClassificationsFailClosed() {
        PayloadMetadata longLived = new PayloadMetadata(CTX, "v1", NOW.minusSeconds(1), NOW.plus(Duration.ofDays(8)),
                PayloadState.STORED, false, 9);
        assertEquals(Decision.DENIED, decision(Operation.OPEN, longLived, CURRENT));
        PayloadMetadata future = new PayloadMetadata(CTX, "v1", NOW.plusSeconds(1), NOW.plusSeconds(60),
                PayloadState.STORED, false, 9);
        assertEquals(Decision.DENIED, decision(Operation.OPEN, future, CURRENT));
        for (Classification c : new Classification[]{Classification.AUTHENTICATION_SECRET, Classification.UNCLASSIFIED}) {
            Context forbidden = new Context("org-1", CTX.resourceKind(), CTX.resourceId(), 3, CTX.payloadId(), c, CTX.purpose());
            PayloadMetadata p = new PayloadMetadata(forbidden, "v1", NOW.minusSeconds(1), NOW.plusSeconds(1),
                    PayloadState.STORED, false, 9);
            assertEquals(Decision.DENIED, evaluate(new Intent("actor-1", forbidden, Operation.OPEN, 5, 9, 2),
                    new Grant("actor-1", forbidden, Operation.OPEN, NOW.plusSeconds(1), 5, false),
                    p, CURRENT, LIMITS, NOW));
        }
    }

    @Test void malformedMetadataAndIdentifiersAreRejectedWithoutLeakage() {
        assertThrows(IllegalArgumentException.class, () -> new RetentionLimits(Duration.ZERO, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new RetentionLimits(Duration.ofHours(1), Duration.ofDays(1)));
        assertThrows(IllegalArgumentException.class, () -> new PayloadMetadata(CTX, "bad secret", NOW, NOW,
                PayloadState.STORED, false, 9));
        for (Object value : new Object[]{intent(Operation.OPEN), grant(Operation.OPEN), CURRENT, payload(PayloadState.STORED)}) {
            assertFalse(value.toString().contains("org-1"));
            assertFalse(value.toString().contains("actor-1"));
            assertFalse(value.toString().contains("payload-1"));
        }
    }
}
