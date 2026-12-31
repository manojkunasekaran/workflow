package com.app.common.model.mcp;

import com.app.common.model.mcp.McpServicePrincipalVerifier.*;
import com.app.common.model.mcp.McpTenantDiscovery.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class McpTenantDiscoveryTest {
    static final Instant NOW = Instant.parse("2026-12-30T12:00:00Z");
    static final String TOKEN = "wap_mcp_v1_" + Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
    static final String DIGEST = McpServicePrincipalVerifier.digestForLookup(TOKEN).orElseThrow();

    private static GrantSnapshot grant(String organization, long revision, boolean revoked, Set<Scope> scopes) {
        return new GrantSnapshot(DIGEST,"cred","subject",organization,organization,revision,1L,
                true,revoked,true,true,true,NOW.minusSeconds(1),NOW.plusSeconds(60),scopes);
    }

    private static McpServicePrincipalVerifier verifier(AtomicReference<GrantSnapshot> current) {
        return new McpServicePrincipalVerifier(d -> List.of(current.get()), Clock.fixed(NOW,ZoneOffset.UTC));
    }

    private static CatalogRow row(String name) { return row("org-a","org-a","org-a",name, name, 2,2,2,true,true,true,true); }
    private static CatalogRow row(String regOrg,String workflowOrg,String snapshotOrg,String name,String snapshotName,
                                  long pin,long published,long snapshot,boolean active,boolean pub,boolean snapshotPub,boolean snapshotActive) {
        return new CatalogRow(regOrg,"wf",active,name,pin,workflowOrg,"wf",pub,published,snapshotOrg,"wf",
                snapshot,snapshotPub,snapshotActive,snapshotName);
    }

    private static AtomicReference<GrantSnapshot> current() {
        return new AtomicReference<>(grant("org-a",1,false,Set.of(Scope.DISCOVER)));
    }

    @Test void verifiedTenantAndKeysetPageBound() {
        var current = current();
        AtomicInteger calls = new AtomicInteger();
        var service = new McpTenantDiscovery(verifier(current), (p,after,limit) -> {
            assertEquals("org-a",p.organizationId());
            assertEquals(Set.of(Scope.DISCOVER),p.scopes());
            assertEquals(3,limit);
            calls.incrementAndGet();
            return after == null ? new CatalogSnapshot(true,List.of(row("alpha"),row("beta"),row("delta")))
                    : new CatalogSnapshot(true,List.of(row("delta")));
        });
        var page = service.discover(TOKEN,null,2).orElseThrow();
        assertEquals(List.of(new Tool("alpha",2),new Tool("beta",2)),page.tools());
        assertEquals("beta",page.nextAfterName());
        var next = service.discover(TOKEN,page.nextAfterName(),2).orElseThrow();
        assertEquals(List.of(new Tool("delta",2)),next.tools());
        assertNull(next.nextAfterName());
        assertEquals(2,calls.get());
    }

    @Test void noLookupWithoutDiscoverAndValidBounds() {
        var current = new AtomicReference<>(grant("org-a",1,false,Set.of(Scope.INVOKE)));
        var calls = new AtomicInteger();
        var service = new McpTenantDiscovery(verifier(current),(p,a,l) -> {calls.incrementAndGet();return new CatalogSnapshot(true,List.of());});
        assertTrue(service.discover(TOKEN,null,10).isEmpty());
        assertTrue(service.discover(TOKEN,null,101).isEmpty());
        assertTrue(service.discover(TOKEN,"../other",1).isEmpty());
        assertTrue(service.discover("invalid",null,1).isEmpty());
        assertEquals(0,calls.get());
    }

    @Test void deniesEntirePageIfAnyForeignOrWrongPinRowEvenLookahead() {
        var bad = List.of(
                row("org-b","org-a","org-a","z","z",2,2,2,true,true,true,true),
                row("org-a","org-b","org-a","z","z",2,2,2,true,true,true,true),
                row("org-a","org-a","org-b","z","z",2,2,2,true,true,true,true),
                row("org-a","org-a","org-a","z","other",2,2,2,true,true,true,true),
                row("org-a","org-a","org-a","z","z",1,2,2,true,true,true,true),
                row("org-a","org-a","org-a","z","z",2,2,1,true,true,true,true),
                row("org-a","org-a","org-a","z","z",2,2,2,false,true,true,true),
                row("org-a","org-a","org-a","z","z",2,2,2,true,false,true,true),
                row("org-a","org-a","org-a","z","z",2,2,2,true,true,false,true),
                row("org-a","org-a","org-a","z","z",2,2,2,true,true,true,false));
        for (var invalid : bad) {
            var service = new McpTenantDiscovery(verifier(current()),(p,a,l)->new CatalogSnapshot(true,List.of(row("alpha"),invalid)));
            assertTrue(service.discover(TOKEN,null,1).isEmpty());
        }
    }

    @Test void duplicateNamesAndUnverifiedGlobalTenantUniquenessDeny() {
        for (var snapshot : List.of(new CatalogSnapshot(false,List.of(row("alpha"))),
                new CatalogSnapshot(true,List.of(row("alpha"),row("alpha"))),
                new CatalogSnapshot(true,List.of(row("beta"),row("alpha"))),
                new CatalogSnapshot(true,List.of(row("alpha"),row("beta"),row("delta"))))) {
            var service = new McpTenantDiscovery(verifier(current()),(p,a,l)->snapshot);
            assertTrue(service.discover(TOKEN,null,1).isEmpty());
        }
        var service = new McpTenantDiscovery(verifier(current()),(p,a,l)->new CatalogSnapshot(true,List.of(row("alpha"))));
        assertTrue(service.discover(TOKEN,"alpha",1).isEmpty());
    }

    @Test void rechecksGrantAfterLookupRevocationEpochTenantAndScopeChange() {
        for (var replacement : List.of(grant("org-a",1,true,Set.of(Scope.DISCOVER)),
                grant("org-a",2,false,Set.of(Scope.DISCOVER)),grant("org-b",1,false,Set.of(Scope.DISCOVER)),
                grant("org-a",1,false,Set.of(Scope.DISCOVER,Scope.INVOKE)))) {
            var current = current();
            var service = new McpTenantDiscovery(verifier(current),(p,a,l)->{
                current.set(replacement);
                return new CatalogSnapshot(true,List.of(row("alpha")));
            });
            assertTrue(service.discover(TOKEN,null,1).isEmpty());
        }
    }

    @Test void genericDenialOnAdapterErrorAndEmptyAuthorizedPage() {
        var unavailable = new McpTenantDiscovery(verifier(current()),(p,a,l)->{throw new IllegalStateException("private data");});
        assertTrue(unavailable.discover(TOKEN,null,2).isEmpty());
        var empty = new McpTenantDiscovery(verifier(current()),(p,a,l)->new CatalogSnapshot(true,List.of()));
        assertEquals(new Page(List.of(),null),empty.discover(TOKEN,null,2).orElseThrow());
    }
}
