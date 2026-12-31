package com.app.common.model.mcp;

import com.app.common.model.mcp.McpServicePrincipalVerifier.Principal;
import com.app.common.model.mcp.McpServicePrincipalVerifier.Scope;

import java.util.*;
import java.util.regex.Pattern;

/** Dormant read-only name/version discovery boundary; no session, transport, bean, or repository implementation. */
public final class McpTenantDiscovery {
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.-]{1,64}");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final int MAX_PAGE = 100;

    /**
     * Actual adapter must read a consistent current catalog snapshot: explicit principal organization
     * filter on registration, workflow and version; active MCP registration and published pin only;
     * simple binary order by name, exclusive afterName (null means start), <= requested limit.
     * Verify authoritative tenant-active-name unique constraint/readiness first, no global lookup,
     * legacy/draft fallback, or scanning other tenants. Throw when consistency is uncertain.
     * Project only fields below (no workflow data, arguments, defaults or diagnostics).
     */
    @FunctionalInterface
    public interface CatalogLookup {
        CatalogSnapshot findPage(Principal principal, String afterName, int limit);
    }

    public record CatalogSnapshot(boolean uniqueActiveNamesVerified, List<CatalogRow> rows) {
        public CatalogSnapshot {
            rows = List.copyOf(rows);
        }
    }

    public record CatalogRow(String registrationOrganizationId, String registrationWorkflowId,
            boolean activeMcpRegistration, String registrationName, long registrationPinnedVersion,
            String workflowOrganizationId, String workflowId, boolean workflowPublished,
            long publishedVersion, String snapshotOrganizationId, String snapshotWorkflowId,
            long snapshotVersion, boolean publishedSnapshot, boolean activeMcpSnapshot,
            String snapshotToolName) {
        @Override public String toString() { return "CatalogRow[redacted]"; }
    }

    public record Tool(String name, long version) {}
    public record Page(List<Tool> tools, String nextAfterName) {
        public Page { tools = List.copyOf(tools); }
    }

    private final McpServicePrincipalVerifier verifier;
    private final CatalogLookup catalog;

    public McpTenantDiscovery(McpServicePrincipalVerifier verifier, CatalogLookup catalog) {
        this.verifier = Objects.requireNonNull(verifier);
        this.catalog = Objects.requireNonNull(catalog);
    }

    /** Empty is generic denial, including invalid cursor, unauthorized or inconsistent catalog.
     * Cursor is a lexical position, never authorization; each call verifies current grant independently.
     */
    public Optional<Page> discover(String token, String afterName, int limit) {
        if (limit < 1 || limit > MAX_PAGE || (afterName != null && !validName(afterName))) return Optional.empty();
        try {
            var initial = verifier.verify(token, Scope.DISCOVER);
            if (initial.isEmpty()) return Optional.empty();
            Principal principal = initial.get();
            CatalogSnapshot snapshot = catalog.findPage(principal, afterName, limit + 1);
            if (snapshot == null || !snapshot.uniqueActiveNamesVerified()
                    || snapshot.rows().size() > limit + 1) return Optional.empty();

            List<Tool> tools = new ArrayList<>();
            String previous = afterName;
            for (CatalogRow row : snapshot.rows()) {
                if (!valid(principal.organizationId(), row) ||
                        (previous != null && row.registrationName().compareTo(previous) <= 0)) return Optional.empty();
                previous = row.registrationName();
                if (tools.size() < limit) tools.add(new Tool(row.registrationName(), row.snapshotVersion()));
            }
            // Verify again immediately before disclosure; grant epochs and scopes cannot silently switch.
            var finalGrant = verifier.verify(token, Scope.DISCOVER);
            if (finalGrant.isEmpty() || !sameGrant(principal, finalGrant.get())) return Optional.empty();
            String next = snapshot.rows().size() > limit ? tools.getLast().name() : null;
            return Optional.of(new Page(tools, next));
        } catch (RuntimeException invalidOrUnavailable) {
            // No raw data or error detail in denial.
            return Optional.empty();
        }
    }

    private static boolean valid(String org, CatalogRow row) {
        return row != null && org.equals(row.registrationOrganizationId())
                && org.equals(row.workflowOrganizationId()) && org.equals(row.snapshotOrganizationId())
                && validId(row.registrationWorkflowId())
                && row.registrationWorkflowId().equals(row.workflowId()) && row.workflowId().equals(row.snapshotWorkflowId())
                && row.activeMcpRegistration() && row.workflowPublished() && row.publishedSnapshot() && row.activeMcpSnapshot()
                && validName(row.registrationName()) && row.registrationName().equals(row.snapshotToolName())
                && row.registrationPinnedVersion() > 0 && row.registrationPinnedVersion() == row.publishedVersion()
                && row.publishedVersion() == row.snapshotVersion();
    }

    private static boolean sameGrant(Principal a, Principal b) {
        return a.organizationId().equals(b.organizationId()) && a.credentialId().equals(b.credentialId())
                && a.subjectId().equals(b.subjectId()) && a.credentialRevision() == b.credentialRevision()
                && a.policyRevision() == b.policyRevision() && a.expiresAt().equals(b.expiresAt())
                && a.scopes().equals(b.scopes());
    }

    private static boolean validName(String value) { return value != null && NAME.matcher(value).matches(); }
    private static boolean validId(String value) { return value != null && ID.matcher(value).matches(); }
}
