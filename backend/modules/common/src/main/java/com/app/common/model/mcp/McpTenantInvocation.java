package com.app.common.model.mcp;

import com.app.common.model.mcp.McpServicePrincipalVerifier.Principal;
import com.app.common.model.mcp.McpServicePrincipalVerifier.Scope;
import com.app.common.model.mcp.McpTenantDiscovery.CatalogRow;
import com.app.common.model.mcp.McpTenantDiscovery.CatalogSnapshot;

import java.util.Objects;
import java.util.Optional;

/**
 * Dormant exact-name invocation preflight. A successful candidate is NOT an admission permit.
 * No input acceptance, token transport, schema, task execution or external side effect here.
 */
public final class McpTenantInvocation {
    /**
     * Read a bounded primary snapshot using exact verified organization + exact name, current
     * active canonical registration, current published pointer and immutable active MCP snapshot.
     * Verify tenant-name uniqueness and readiness; return at most two matches so ambiguity denies.
     * Never query a legacy/global catalog or accept caller-specified tenant, workflow or version.
     */
    @FunctionalInterface
    public interface ExactCatalogLookup {
        CatalogSnapshot findExact(Principal principal,String toolName);
    }

    /**
     * In-memory preflight candidate only. No public constructor, no transport serialization,
     * no authority to enqueue or execute. A future admission transaction MUST freshly verify
     * current credential, policy, subject, registration, name and pin with quota/idempotency CAS.
     */
    public static final class Candidate {
        private final Principal principal;
        private final String toolName;
        private final String workflowId;
        private final long publishedVersion;

        private Candidate(Principal principal,CatalogRow row) {
            this.principal = principal;
            toolName = row.registrationName();
            workflowId = row.workflowId();
            publishedVersion = row.snapshotVersion();
        }

        public Principal principal() { return principal; }
        public String toolName() { return toolName; }
        public String workflowId() { return workflowId; }
        public long publishedVersion() { return publishedVersion; }
        @Override public String toString() { return "McpInvocationPreflightCandidate[redacted]"; }
    }

    private final McpServicePrincipalVerifier verifier;
    private final ExactCatalogLookup catalog;

    public McpTenantInvocation(McpServicePrincipalVerifier verifier,ExactCatalogLookup catalog) {
        this.verifier = Objects.requireNonNull(verifier);
        this.catalog = Objects.requireNonNull(catalog);
    }

    /** Generic empty denial, including unknown, unauthorized, ambiguous or unavailable. */
    public Optional<Candidate> preflight(String token,String toolName) {
        if (!McpTenantDiscovery.validName(toolName)) return Optional.empty();
        try {
            var initial = verifier.verify(token,Scope.INVOKE);
            if (initial.isEmpty()) return Optional.empty();
            Principal principal = initial.get();
            CatalogSnapshot snapshot = catalog.findExact(principal,toolName);
            if (snapshot == null || !snapshot.uniqueActiveNamesVerified() || snapshot.rows().size() != 1)
                return Optional.empty();
            CatalogRow row = snapshot.rows().getFirst();
            if (!McpTenantDiscovery.valid(principal.organizationId(),row) || !toolName.equals(row.registrationName()))
                return Optional.empty();
            var current = verifier.verify(token,Scope.INVOKE);
            if (current.isEmpty() || !McpServicePrincipalVerifier.sameAuthority(principal,current.get()))
                return Optional.empty();
            return Optional.of(new Candidate(current.get(),row));
        } catch (RuntimeException invalidOrUnavailable) {
            // No raw caller/tool/DB details or grant identifiers in denial.
            return Optional.empty();
        }
    }
}
