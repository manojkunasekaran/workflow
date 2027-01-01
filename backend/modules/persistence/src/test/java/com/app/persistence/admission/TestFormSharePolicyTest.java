package com.app.persistence.admission;

import com.app.common.model.trigger.FormEnvironment;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class TestFormSharePolicyTest {
    private static final TestFormSharePolicy.Scope SCOPE =
            new TestFormSharePolicy.Scope("org", "workflow", FormEnvironment.TEST, "test-registration", "immutable-revision");
    private static final TestFormSharePolicy.Policy UNBOUNDED = new TestFormSharePolicy.Policy(true, null);
    private static final TestFormSharePolicy.Policy BOUNDED = new TestFormSharePolicy.Policy(true, Duration.ofDays(7));
    private static final Instant NOW = Instant.parse("2027-01-01T00:00:00Z");
    private static final TestFormSharePolicy.Expiry DEFAULT =
            new TestFormSharePolicy.Expiry(TestFormSharePolicy.ExpiryKind.DEFAULT, null);
    private static final TestFormSharePolicy.Expiry NEVER =
            new TestFormSharePolicy.Expiry(TestFormSharePolicy.ExpiryKind.NEVER, null);

    @Test
    void neverDefaultWhenPermittedAndEachBearerIsRandomAndHashed() {
        var first = TestFormSharePolicy.issue(SCOPE, UNBOUNDED, DEFAULT, "issuer", NOW);
        var second = TestFormSharePolicy.issue(SCOPE, UNBOUNDED, DEFAULT, "issuer", NOW);
        assertNull(first.grant().expiresAt());
        assertEquals(43, first.bearer().length());
        assertNotEquals(first.bearer(), second.bearer());
        assertNotEquals(first.grant().tokenHash(), second.grant().tokenHash());
        assertEquals(TestFormSharePolicy.lookupHash(first.bearer()), first.grant().tokenHash());
        assertEquals(64, first.grant().tokenHash().length());
        assertTrue(TestFormSharePolicy.matches(first.grant(), first.bearer(), SCOPE, UNBOUNDED,
                NOW.plus(Duration.ofDays(180))));
        assertFalse(TestFormSharePolicy.matches(first.grant(), second.bearer(), SCOPE, UNBOUNDED, NOW));
        assertFalse(first.toString().contains(first.bearer()));
        assertFalse(first.grant().toString().contains(first.grant().tokenHash()));
    }

    @Test
    void cappedPolicyDefaultsToCapAndExplicitNeverOrExcessFails() {
        var issued = TestFormSharePolicy.issue(SCOPE, BOUNDED, DEFAULT, "issuer", NOW);
        assertEquals(NOW.plus(Duration.ofDays(7)), issued.grant().expiresAt());
        assertThrows(IllegalArgumentException.class,
                () -> TestFormSharePolicy.issue(SCOPE, BOUNDED, NEVER, "issuer", NOW));
        assertThrows(IllegalArgumentException.class, () -> TestFormSharePolicy.issue(SCOPE, BOUNDED,
                new TestFormSharePolicy.Expiry(TestFormSharePolicy.ExpiryKind.FINITE, Duration.ofDays(8)),
                "issuer", NOW));
        assertNull(TestFormSharePolicy.issue(SCOPE, UNBOUNDED, NEVER, "issuer", NOW).grant().expiresAt());
        var shortGrant = TestFormSharePolicy.issue(SCOPE, BOUNDED,
                new TestFormSharePolicy.Expiry(TestFormSharePolicy.ExpiryKind.FINITE, Duration.ofHours(1)),
                "issuer", NOW);
        assertEquals(NOW.plusSeconds(3600), shortGrant.grant().expiresAt());
        assertTrue(TestFormSharePolicy.matches(shortGrant.grant(), shortGrant.bearer(), SCOPE, BOUNDED, NOW));
        assertTrue(TestFormSharePolicy.matches(issued.grant(), issued.bearer(), SCOPE, BOUNDED,
                issued.grant().expiresAt().minusNanos(1)));
        assertFalse(TestFormSharePolicy.matches(issued.grant(), issued.bearer(), SCOPE, BOUNDED,
                issued.grant().expiresAt()));
        assertFalse(TestFormSharePolicy.matches(issued.grant(), issued.bearer(), SCOPE, BOUNDED,
                NOW.minusSeconds(1)));
    }

    @Test
    void disabledOrTightenedPolicyInvalidatesExistingGrants() {
        var never = TestFormSharePolicy.issue(SCOPE, UNBOUNDED, DEFAULT, "issuer", NOW);
        var finite = TestFormSharePolicy.issue(SCOPE, BOUNDED, DEFAULT, "issuer", NOW);
        var off = new TestFormSharePolicy.Policy(false, null);
        var shortCap = new TestFormSharePolicy.Policy(true, Duration.ofDays(1));
        assertThrows(IllegalArgumentException.class,
                () -> TestFormSharePolicy.issue(SCOPE, off, DEFAULT, "issuer", NOW));
        assertFalse(TestFormSharePolicy.matches(never.grant(), never.bearer(), SCOPE, off, NOW));
        assertFalse(TestFormSharePolicy.matches(never.grant(), never.bearer(), SCOPE, BOUNDED, NOW));
        assertFalse(TestFormSharePolicy.matches(finite.grant(), finite.bearer(), SCOPE, shortCap, NOW));
        assertFalse(TestFormSharePolicy.matches(finite.grant(), finite.bearer(), SCOPE, null, NOW));
    }

    @Test
    void tenantWorkflowRegistrationAndRevisionAreAllRequired() {
        var issued = TestFormSharePolicy.issue(SCOPE, UNBOUNDED, DEFAULT, "issuer", NOW);
        for (var foreign : new TestFormSharePolicy.Scope[] {
                new TestFormSharePolicy.Scope("other", "workflow", FormEnvironment.TEST, "test-registration", "immutable-revision"),
                new TestFormSharePolicy.Scope("org", "other", FormEnvironment.TEST, "test-registration", "immutable-revision"),
                new TestFormSharePolicy.Scope("org", "workflow", FormEnvironment.TEST, "other", "immutable-revision"),
                new TestFormSharePolicy.Scope("org", "workflow", FormEnvironment.TEST, "test-registration", "next-revision")
        }) {
            assertFalse(TestFormSharePolicy.matches(issued.grant(), issued.bearer(), foreign, UNBOUNDED, NOW));
        }
        assertFalse(TestFormSharePolicy.matches(issued.grant(), issued.bearer(), null, UNBOUNDED, NOW));
        assertThrows(IllegalArgumentException.class, () -> new TestFormSharePolicy.Scope(
                "org", "workflow", FormEnvironment.PROD, "test-registration", "immutable-revision"));
    }

    @Test
    void malformedAndNonCanonicalBearerNeverResolve() {
        var issued = TestFormSharePolicy.issue(SCOPE, UNBOUNDED, DEFAULT, "issuer", NOW);
        String bearer = issued.bearer();
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        // A 32-byte canonical Base64URL encoding leaves two low bits unused.
        int last = alphabet.indexOf(bearer.charAt(42));
        String alias = bearer.substring(0, 42) + alphabet.charAt(last + 1);
        for (String malformed : new String[]{null, "", bearer + "=", bearer + "x", alias,
                "!" + bearer.substring(1), bearer.substring(1), " ".repeat(43), "x".repeat(1000)}) {
            assertNull(TestFormSharePolicy.lookupHash(malformed));
            assertFalse(TestFormSharePolicy.matches(issued.grant(), malformed, SCOPE, UNBOUNDED, NOW));
        }
    }

    @Test
    void revocationIsTenantBoundPermanentAndHasSafeMetadata() {
        var first = TestFormSharePolicy.issue(SCOPE, UNBOUNDED, DEFAULT, "issuer", NOW);
        var second = TestFormSharePolicy.issue(SCOPE, UNBOUNDED, DEFAULT, "issuer", NOW);
        assertThrows(IllegalArgumentException.class,
                () -> TestFormSharePolicy.revoke(first.grant(), "other", "admin", NOW));
        var revoked = TestFormSharePolicy.revoke(first.grant(), "org", "admin", NOW.plusSeconds(1));
        assertFalse(TestFormSharePolicy.matches(revoked, first.bearer(), SCOPE, UNBOUNDED, NOW.plusSeconds(2)));
        assertTrue(TestFormSharePolicy.matches(second.grant(), second.bearer(), SCOPE, UNBOUNDED, NOW.plusSeconds(2)));
        assertSame(revoked, TestFormSharePolicy.revoke(revoked, "org", "another", NOW.plusSeconds(3)));
        var metadata = TestFormSharePolicy.revocationMetadata(revoked);
        assertEquals(TestFormSharePolicy.AuditAction.TEST_FORM_SHARE_REVOKED, metadata.action());
        assertEquals("admin", metadata.actorId());
        assertEquals(first.grant().shareId(), metadata.shareId());
        assertFalse(metadata.toString().contains(first.bearer()));
        assertFalse(metadata.toString().contains(first.grant().tokenHash()));
        assertEquals("issuer", TestFormSharePolicy.issuanceMetadata(first.grant()).actorId());
    }

    @Test
    void invalidExpiryParametersAreRejected() {
        for (Duration invalid : new Duration[]{null, Duration.ZERO, Duration.ofSeconds(-1), Duration.ofMillis(1)}) {
            assertThrows(IllegalArgumentException.class,
                    () -> new TestFormSharePolicy.Expiry(TestFormSharePolicy.ExpiryKind.FINITE, invalid));
        }
        assertThrows(IllegalArgumentException.class,
                () -> new TestFormSharePolicy.Policy(true, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> TestFormSharePolicy.issue(SCOPE, UNBOUNDED,
                new TestFormSharePolicy.Expiry(TestFormSharePolicy.ExpiryKind.FINITE, Duration.ofSeconds(Long.MAX_VALUE)),
                "issuer", NOW));
        // Java Instant can represent values whose milliseconds cannot be stored as BSON Date.
        assertThrows(IllegalArgumentException.class, () -> TestFormSharePolicy.issue(SCOPE, UNBOUNDED,
                new TestFormSharePolicy.Expiry(TestFormSharePolicy.ExpiryKind.FINITE, Duration.ofSeconds(10_000_000_000_000_000L)),
                "issuer", NOW));
    }
}
