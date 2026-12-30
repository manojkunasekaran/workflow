package com.app.common.model.mcp;

import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.app.common.model.mcp.McpServicePrincipalVerifier.*;
import static org.junit.jupiter.api.Assertions.*;

class McpServicePrincipalVerifierTest {
    private static final Instant NOW = Instant.parse("2026-12-30T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String TOKEN = token((byte) 7);
    private static final String DIGEST = digestForLookup(TOKEN).orElseThrow();

    private static String token(byte value) {
        byte[] bytes = new byte[32]; Arrays.fill(bytes, value);
        return "wap_mcp_v1_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static GrantSnapshot grant(String digest, String org, String policyOrg,
            long credentialRevision, long policyRevision, boolean credentialEnabled, boolean revoked,
            boolean organizationEnabled, boolean subjectEnabled, boolean inboundEnabled, Instant notBefore, Instant expiresAt,
            Set<Scope> scopes) {
        return new GrantSnapshot(digest, "credential-1", "service-1", org, policyOrg,
                credentialRevision, policyRevision, credentialEnabled, revoked, organizationEnabled,
                subjectEnabled, inboundEnabled, notBefore, expiresAt, scopes);
    }

    private static GrantSnapshot active() {
        return grant(DIGEST, "org-a", "org-a", 2, 3, true, false, true, true, true,
                NOW.minusSeconds(1), NOW.plusSeconds(30), Set.of(Scope.DISCOVER));
    }

    @Test void validLookupReturnsServerOwnedIdentityAndOnlyGrantedScopes() {
        var verifier = new McpServicePrincipalVerifier(digest -> {
            assertEquals(DIGEST, digest);
            assertNotEquals(TOKEN, digest);
            return List.of(active());
        }, CLOCK);
        Principal identity = verifier.verify(TOKEN, Scope.DISCOVER).orElseThrow();
        assertEquals("org-a", identity.organizationId());
        assertEquals("credential-1", identity.credentialId());
        assertEquals("service-1", identity.subjectId());
        assertEquals(2, identity.credentialRevision());
        assertEquals(3, identity.policyRevision());
        assertEquals(NOW.plusSeconds(30), identity.expiresAt());
        assertEquals(Set.of(Scope.DISCOVER), identity.scopes());
        assertThrows(UnsupportedOperationException.class, () -> identity.scopes().add(Scope.INVOKE));
        assertTrue(verifier.verify(TOKEN, Scope.INVOKE).isEmpty());
        assertFalse(identity.toString().contains(DIGEST));
        assertFalse(active().toString().contains(DIGEST));
    }

    @Test void invalidOrLegacyFormatsDoNotReachStore() {
        var count = new AtomicInteger();
        var verifier = new McpServicePrincipalVerifier(digest -> { count.incrementAndGet(); return List.of(active()); }, CLOCK);
        for (String raw : new String[]{null, "", "mcp_" + TOKEN.substring(11), " " + TOKEN, TOKEN + " ",
                TOKEN + "=", "Bearer " + TOKEN, TOKEN.substring(0, TOKEN.length()-1)+"!",
                TOKEN.substring(0,TOKEN.length()-1)+"1", "x".repeat(1000)}) {
            assertTrue(verifier.verify(raw, Scope.DISCOVER).isEmpty());
        }
        assertTrue(verifier.verify(TOKEN, null).isEmpty());
        assertEquals(0, count.get());
    }

    @Test void missingAmbiguousMismatchedAndUnavailableStoreFailClosed() {
        for (List<GrantSnapshot> matches : List.of(List.<GrantSnapshot>of(), List.of(active(), active()),
                List.of(grant(digestForLookup(token((byte) 8)).orElseThrow(), "org-a", "org-a", 1, 1,
                        true,false,true,true,true,NOW.minusSeconds(1),NOW.plusSeconds(1),Set.of(Scope.DISCOVER))))) {
            assertTrue(new McpServicePrincipalVerifier(d -> matches, CLOCK).verify(TOKEN, Scope.DISCOVER).isEmpty());
        }
        assertTrue(new McpServicePrincipalVerifier(d -> null, CLOCK).verify(TOKEN, Scope.DISCOVER).isEmpty());
        assertTrue(new McpServicePrincipalVerifier(d -> { throw new IllegalStateException("private store failure"); }, CLOCK)
                .verify(TOKEN, Scope.DISCOVER).isEmpty());
    }

    @Test void inconsistentTenantOrPolicyRevisionsDeny() {
        for (GrantSnapshot invalid : List.of(
            grant(DIGEST,"org-a","org-b",1,1,true,false,true,true,true,NOW,NOW.plusSeconds(1),Set.of(Scope.DISCOVER)),
            grant(DIGEST,"org-a","org-a",0,1,true,false,true,true,true,NOW,NOW.plusSeconds(1),Set.of(Scope.DISCOVER)),
            grant(DIGEST,"org-a","org-a",1,0,true,false,true,true,true,NOW,NOW.plusSeconds(1),Set.of(Scope.DISCOVER)),
            grant(DIGEST,"","",1,1,true,false,true,true,true,NOW,NOW.plusSeconds(1),Set.of(Scope.DISCOVER)))) {
            assertTrue(new McpServicePrincipalVerifier(d -> List.of(invalid), CLOCK).verify(TOKEN, Scope.DISCOVER).isEmpty());
        }
    }

    @Test void disabledRevokedExpiredAndNotYetValidDeny() {
        for (GrantSnapshot invalid : List.of(
            grant(DIGEST,"org-a","org-a",1,1,false,false,true,true,true,NOW,NOW.plusSeconds(1),Set.of(Scope.DISCOVER)),
            grant(DIGEST,"org-a","org-a",1,1,true,true,true,true,true,NOW,NOW.plusSeconds(1),Set.of(Scope.DISCOVER)),
            grant(DIGEST,"org-a","org-a",1,1,true,false,false,true,true,NOW,NOW.plusSeconds(1),Set.of(Scope.DISCOVER)),
            grant(DIGEST,"org-a","org-a",1,1,true,false,true,true,false,NOW,NOW.plusSeconds(1),Set.of(Scope.DISCOVER)),
            grant(DIGEST,"org-a","org-a",1,1,true,false,true,false,true,NOW,NOW.plusSeconds(1),Set.of(Scope.DISCOVER)),
            grant(DIGEST,"org-a","org-a",1,1,true,false,true,true,true,NOW.minusSeconds(1),NOW,Set.of(Scope.DISCOVER)),
            grant(DIGEST,"org-a","org-a",1,1,true,false,true,true,true,NOW.plusSeconds(1),NOW.plusSeconds(3),Set.of(Scope.DISCOVER)),
            grant(DIGEST,"org-a","org-a",1,1,true,false,true,true,true,NOW,null,Set.of(Scope.DISCOVER)))) {
            assertTrue(new McpServicePrincipalVerifier(d -> List.of(invalid), CLOCK).verify(TOKEN, Scope.DISCOVER).isEmpty());
        }
    }

    @Test void everyCallRechecksCurrentGrantAndRevocation() {
        var snapshot = new AtomicReference<>(active());
        var verifier = new McpServicePrincipalVerifier(d -> List.of(snapshot.get()), CLOCK);
        assertTrue(verifier.verify(TOKEN, Scope.DISCOVER).isPresent());
        snapshot.set(grant(DIGEST,"org-a","org-a",3,3,true,true,true,true,true,NOW,NOW.plusSeconds(1),Set.of(Scope.DISCOVER)));
        assertTrue(verifier.verify(TOKEN, Scope.DISCOVER).isEmpty());
    }
}
