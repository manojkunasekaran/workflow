package com.app.common.model.mcp;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Dormant inbound service identity boundary. No transport, bean, persistence adapter or issuer.
 * Its only authority source is a fresh digest-indexed server grant snapshot.
 */
public final class McpServicePrincipalVerifier {
    private static final String PREFIX = "wap_mcp_v1_";
    private static final Pattern SECRET = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final byte[] DOMAIN = "wap:mcp:service:v1\0".getBytes(StandardCharsets.US_ASCII);

    public enum Scope { DISCOVER, INVOKE }

    /**
     * Adapter contract: exact globally unique digest key; at most two matches, including revoked
     * records. Load credential, owning org, active delegated service subject and authoritative policy from one consistent current
     * snapshot, intersect credential, subject and organization-policy scopes; never cache authorization or filter out duplicates. Throw on outage or uncertainty.
     * No lookup by user-supplied organization, token prefix or target workflow.
     */
    @FunctionalInterface
    public interface GrantLookup {
        List<GrantSnapshot> findByDigest(String digest);
    }

    public record GrantSnapshot(String digest, String credentialId, String subjectId,
            String credentialOrganizationId, String policyOrganizationId, long credentialRevision,
            long policyRevision, boolean credentialEnabled, boolean revoked, boolean organizationEnabled,
            boolean subjectEnabled, boolean inboundEnabled, Instant notBefore, Instant expiresAt, Set<Scope> effectiveScopes) {
        public GrantSnapshot {
            effectiveScopes = effectiveScopes == null ? Set.of() : Set.copyOf(effectiveScopes);
        }
        @Override public String toString() { return "McpGrantSnapshot[redacted]"; }
    }

    /**
     * In-memory result, not a session bearer or serializable transport assertion. Reverify for each
     * request/event; no use as an admission permit. Constructor private to prevent accidental
     * creation from raw request identity.
     */
    public static final class Principal {
        private final String organizationId;
        private final String credentialId;
        private final String subjectId;
        private final long credentialRevision;
        private final long policyRevision;
        private final Instant expiresAt;
        private final Set<Scope> scopes;

        private Principal(GrantSnapshot grant) {
            organizationId = grant.credentialOrganizationId();
            credentialId = grant.credentialId();
            subjectId = grant.subjectId();
            credentialRevision = grant.credentialRevision();
            policyRevision = grant.policyRevision();
            expiresAt = grant.expiresAt();
            scopes = grant.effectiveScopes();
        }
        public String organizationId() { return organizationId; }
        public String credentialId() { return credentialId; }
        public String subjectId() { return subjectId; }
        public long credentialRevision() { return credentialRevision; }
        public long policyRevision() { return policyRevision; }
        public Instant expiresAt() { return expiresAt; }
        public Set<Scope> scopes() { return scopes; }
        @Override public String toString() { return "VerifiedMcpServicePrincipal[redacted]"; }
    }

    /** Compare all verified grant identity/authority properties across bounded pre/post reads. */
    static boolean sameAuthority(Principal a, Principal b) {
        return a != null && b != null && a.organizationId().equals(b.organizationId())
                && a.credentialId().equals(b.credentialId()) && a.subjectId().equals(b.subjectId())
                && a.credentialRevision() == b.credentialRevision() && a.policyRevision() == b.policyRevision()
                && a.expiresAt().equals(b.expiresAt()) && a.scopes().equals(b.scopes());
    }

    private final GrantLookup lookup;
    private final Clock clock;

    public McpServicePrincipalVerifier(GrantLookup lookup, Clock clock) {
        this.lookup = Objects.requireNonNull(lookup);
        this.clock = Objects.requireNonNull(clock);
    }

    /** Accept only a transport-extracted single exact token; all failures return identical denial. */
    public Optional<Principal> verify(String token, Scope requiredScope) {
        if (requiredScope == null) return Optional.empty();
        try {
            Optional<String> digest = digestForLookup(token);
            if (digest.isEmpty()) return Optional.empty();
            List<GrantSnapshot> matches = lookup.findByDigest(digest.get());
            if (matches == null || matches.size() != 1) return Optional.empty();
            GrantSnapshot grant = matches.getFirst();
            if (grant == null || grant.digest() == null || !DIGEST.matcher(grant.digest()).matches()
                    || !MessageDigest.isEqual(HexFormat.of().parseHex(digest.get()),
                            HexFormat.of().parseHex(grant.digest()))) return Optional.empty();
            Instant now = clock.instant(); // evaluate expiry after the lookup, not before it
            if (!validId(grant.credentialId()) || !validId(grant.subjectId())
                    || !validId(grant.credentialOrganizationId())
                    || !grant.credentialOrganizationId().equals(grant.policyOrganizationId())
                    || grant.credentialRevision() < 1 || grant.policyRevision() < 1
                    || !grant.credentialEnabled() || grant.revoked() || !grant.organizationEnabled()
                    || !grant.subjectEnabled() || !grant.inboundEnabled() || grant.notBefore() == null || grant.expiresAt() == null
                    || !grant.notBefore().isBefore(grant.expiresAt()) || now.isBefore(grant.notBefore())
                    || !now.isBefore(grant.expiresAt()) || !grant.effectiveScopes().contains(requiredScope)) {
                return Optional.empty();
            }
            return Optional.of(new Principal(grant));
        } catch (RuntimeException unavailableOrInvalid) {
            // Do not log token, digest, store diagnostics, or unverified tenant identifiers.
            return Optional.empty();
        }
    }

    /**
     * V1 digest key for future provisioning of 256-bit uniformly random opaque service tokens.
     * No token issuance or persisted grant database is implemented. Reject legacy encrypted token,
     * padding, whitespace, noncanonical encodings, alternate token types and oversized inputs.
     */
    public static Optional<String> digestForLookup(String token) {
        if (token == null || token.length() != PREFIX.length() + 43 || !token.startsWith(PREFIX))
            return Optional.empty();
        String encoded = token.substring(PREFIX.length());
        if (!SECRET.matcher(encoded).matches()) return Optional.empty();
        byte[] bytes = Base64.getUrlDecoder().decode(encoded);
        try {
            if (bytes.length != 32 || !Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).equals(encoded))
                return Optional.empty();
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update(DOMAIN);
            return Optional.of(HexFormat.of().formatHex(sha.digest(bytes)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("Required digest unavailable");
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    private static boolean validId(String value) {
        return value != null && ID.matcher(value).matches();
    }
}
