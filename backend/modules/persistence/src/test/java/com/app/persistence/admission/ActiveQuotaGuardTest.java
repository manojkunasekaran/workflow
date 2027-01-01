package com.app.persistence.admission;

import com.app.common.model.quota.ExecutionQuotaPolicy.Limits;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ActiveQuotaGuardTest {
    @Test
    void exactEffectiveAndOperatorEntitlementRemainIndependentAndFinite() {
        var guard = ActiveQuotaGuard.read("org", row());
        assertEquals(2, guard.policy().revision());
        assertEquals(7, guard.entitlementRevision());
        assertEquals(new Limits(2, 3), guard.policy().production());
        assertEquals(new Limits(5, 6), guard.productionEntitlement());
        assertEquals(new Limits(0, 0), guard.policy().test());
        assertTrue(guard.permits(new Limits(0, 6), new Limits(0, 0)));
        assertFalse(guard.permits(new Limits(6, 6), new Limits(0, 0)));
        assertFalse(guard.permits(new Limits(2, 3), new Limits(1, 2)));
        var maximum = row().append("entitlementMonthly", Long.MAX_VALUE).append("monthly", Long.MAX_VALUE);
        assertEquals(Long.MAX_VALUE, ActiveQuotaGuard.read("org", maximum).policy().production().monthly());
    }

    @Test
    void missingMalformedOrAboveEntitlementPolicyNeverBecomesAvailable() {
        for (String required : List.of("entitlementRevision", "entitlementDaily", "entitlementMonthly",
                "entitlementTestDaily", "entitlementTestMonthly", "quotaReadSequence")) {
            var missing = row();
            missing.remove(required);
            assertUnavailable(missing);
        }
        for (Document invalid : List.of(row().append("organizationId", "other-org"),
                row().append("entitlementRevision", 7), row().append("entitlementDaily", -1L),
                row().append("entitlementDaily", "5"), row().append("entitlementDaily", List.of(5L)),
                row().append("daily", 6L), row().append("testDaily", 1L),
                row().append("state", "PREPARED"), row().append("pendingEntitlement", null),
                row().append("stagedTransition", null), row().append("continuityReady", false),
                row().append("zone", "not-a-real-zone"), row().append("zone", "Z"),
                row().append("revision", Long.MAX_VALUE), row().append("quotaReadSequence", -1L),
                row().append("admissionSequence", 0))) assertUnavailable(invalid);
    }

    private static void assertUnavailable(Document row) {
        var error = assertThrows(IllegalStateException.class, () -> ActiveQuotaGuard.read("org", row));
        assertEquals("Quota policy authority unavailable", error.getMessage());
    }

    private static Document row() {
        return new Document("_id", "org").append("organizationId", "org")
                .append("state", "ACTIVE").append("quotaAccountingProtocol", 1).append("continuityReady", true)
                .append("revision", 2L).append("admissionSequence", 1L).append("quotaReadSequence", 0L)
                .append("zone", "UTC").append("daily", 2L).append("monthly", 3L)
                .append("testDaily", 0L).append("testMonthly", 0L)
                .append("entitlementRevision", 7L).append("entitlementDaily", 5L).append("entitlementMonthly", 6L)
                .append("entitlementTestDaily", 0L).append("entitlementTestMonthly", 0L);
    }
}
