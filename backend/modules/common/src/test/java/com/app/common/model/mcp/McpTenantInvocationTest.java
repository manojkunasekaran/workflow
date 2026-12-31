package com.app.common.model.mcp;

import com.app.common.model.mcp.McpServicePrincipalVerifier.*;
import com.app.common.model.mcp.McpTenantDiscovery.*;
import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class McpTenantInvocationTest {
    static final Instant NOW = Instant.parse("2026-12-31T00:00:00Z");
    static final String TOKEN = "wap_mcp_v1_" + Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
    static final String DIGEST = McpServicePrincipalVerifier.digestForLookup(TOKEN).orElseThrow();

    private static GrantSnapshot grant(String org,String subject,long credentialRevision,long policyRevision,
                                       boolean revoked,Set<Scope> scopes,Instant expiry) {
        return new GrantSnapshot(DIGEST,"cred",subject,org,org,credentialRevision,policyRevision,true,revoked,
                true,true,true,NOW.minusSeconds(1),expiry,scopes);
    }
    private static GrantSnapshot good() { return grant("org-a","subject",2L,3L,false,Set.of(Scope.INVOKE),NOW.plusSeconds(60)); }
    private static McpServicePrincipalVerifier verifier(AtomicReference<GrantSnapshot> current) {
        return new McpServicePrincipalVerifier(d -> List.of(current.get()),Clock.fixed(NOW,ZoneOffset.UTC));
    }
    private static CatalogRow row(String org,String name,String snapshotName,long pin,long version,boolean active) {
        return new CatalogRow(org,"wf",active,name,pin,org,"wf",true,pin,org,"wf",version,true,true,snapshotName);
    }
    private static CatalogRow goodRow() { return row("org-a","tool.Name","tool.Name",4,4,true); }

    @Test void invokeOnlyCandidateUsesExactVerifiedTenantAndPin() {
        AtomicReference<GrantSnapshot> current = new AtomicReference<>(good());
        AtomicInteger calls = new AtomicInteger();
        var service = new McpTenantInvocation(verifier(current),(principal,name) -> {
            calls.incrementAndGet();
            assertEquals("org-a",principal.organizationId());
            assertEquals(Set.of(Scope.INVOKE),principal.scopes());
            assertEquals("tool.Name",name);
            return new CatalogSnapshot(true,List.of(goodRow()));
        });
        var candidate = service.preflight(TOKEN,"tool.Name").orElseThrow();
        assertEquals("org-a",candidate.principal().organizationId());
        assertEquals("subject",candidate.principal().subjectId());
        assertEquals(2,candidate.principal().credentialRevision());
        assertEquals("wf",candidate.workflowId());
        assertEquals(4,candidate.publishedVersion());
        assertEquals("tool.Name",candidate.toolName());
        assertEquals(1,calls.get());
        assertEquals(0,McpTenantInvocation.Candidate.class.getConstructors().length);
        assertFalse(candidate.toString().contains("org-a"));
    }

    @Test void invalidTokenScopeOrNameNeverQueriesCatalog() {
        AtomicReference<GrantSnapshot> current = new AtomicReference<>(grant("org-a","subject",2,3,false,
                Set.of(Scope.DISCOVER),NOW.plusSeconds(60)));
        AtomicInteger calls = new AtomicInteger();
        var service = new McpTenantInvocation(verifier(current),(p,n) -> {
            calls.incrementAndGet(); return new CatalogSnapshot(true,List.of(goodRow()));
        });
        assertTrue(service.preflight(TOKEN,"tool.Name").isEmpty());
        current.set(good());
        for (String name : List.of("", "space name","../bad/name","a".repeat(65),"☃"))
            assertTrue(service.preflight(TOKEN,name).isEmpty());
        assertTrue(service.preflight(TOKEN,null).isEmpty());
        assertTrue(service.preflight("invalid","tool.Name").isEmpty());
        assertEquals(0,calls.get());
    }

    @Test void absentDuplicateOrUnverifiedCatalogDenies() {
        for (CatalogSnapshot snapshot : List.of(new CatalogSnapshot(false,List.of(goodRow())),
                new CatalogSnapshot(true,List.of()),new CatalogSnapshot(true,List.of(goodRow(),goodRow())))) {
            var service = new McpTenantInvocation(verifier(new AtomicReference<>(good())),(p,n)->snapshot);
            assertTrue(service.preflight(TOKEN,"tool.Name").isEmpty());
        }
    }

    @Test void foreignNameVersionAndDisabledRowsDeny() {
        for (CatalogRow invalid : List.of(row("org-b","tool.Name","tool.Name",4,4,true),
                row("org-a","tool.name","tool.name",4,4,true),row("org-a","tool.Name","other",4,4,true),
                row("org-a","tool.Name","tool.Name",4,5,true),row("org-a","tool.Name","tool.Name",4,4,false),
                new CatalogRow("org-a","wf",true,"tool.Name",4,"org-b","wf",true,4,"org-a","wf",4,true,true,"tool.Name"))) {
            var service = new McpTenantInvocation(verifier(new AtomicReference<>(good())),
                    (p,n)->new CatalogSnapshot(true,List.of(invalid)));
            assertTrue(service.preflight(TOKEN,"tool.Name").isEmpty());
        }
    }

    @Test void changedRevokedSubjectCredentialPolicyScopeOrExpiryDeniesAfterRead() {
        for (GrantSnapshot replacement : List.of(
                grant("org-a","subject",2,3,true,Set.of(Scope.INVOKE),NOW.plusSeconds(60)),
                grant("org-a","other",2,3,false,Set.of(Scope.INVOKE),NOW.plusSeconds(60)),
                grant("org-a","subject",3,3,false,Set.of(Scope.INVOKE),NOW.plusSeconds(60)),
                grant("org-a","subject",2,4,false,Set.of(Scope.INVOKE),NOW.plusSeconds(60)),
                grant("org-b","subject",2,3,false,Set.of(Scope.INVOKE),NOW.plusSeconds(60)),
                grant("org-a","subject",2,3,false,Set.of(Scope.INVOKE,Scope.DISCOVER),NOW.plusSeconds(60)),
                grant("org-a","subject",2,3,false,Set.of(Scope.DISCOVER),NOW.plusSeconds(60)),
                grant("org-a","subject",2,3,false,Set.of(Scope.INVOKE),NOW.plusSeconds(61)))) {
            AtomicReference<GrantSnapshot> current = new AtomicReference<>(good());
            var service = new McpTenantInvocation(verifier(current),(p,n)->{
                current.set(replacement); return new CatalogSnapshot(true,List.of(goodRow()));
            });
            assertTrue(service.preflight(TOKEN,"tool.Name").isEmpty());
        }
    }

    @Test void catalogExceptionOrNullDeniesGenerically() {
        var v = verifier(new AtomicReference<>(good()));
        assertTrue(new McpTenantInvocation(v,(p,n)->{ throw new IllegalStateException("private data"); })
                .preflight(TOKEN,"tool.Name").isEmpty());
        assertTrue(new McpTenantInvocation(v,(p,n)->null).preflight(TOKEN,"tool.Name").isEmpty());
    }
}
