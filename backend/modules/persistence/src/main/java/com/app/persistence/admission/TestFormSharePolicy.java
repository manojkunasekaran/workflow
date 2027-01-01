package com.app.persistence.admission;

import com.app.common.model.trigger.FormEnvironment;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/**
 * External TEST form share capability rules. Deliberately not a Spring bean or entry point:
 * issuance, revocation and use require authoritative, coordinated tenant sources and a
 * transactionally audited, revision-pinned admission path.
 */
final class TestFormSharePolicy {

    private static final int ENTROPY_BYTES = 32;
    private static final int TOKEN_LENGTH = 43;
    private static final SecureRandom RANDOM = new SecureRandom();

    private TestFormSharePolicy() {}

    /**
     * revisionId is an immutable, non-reused source revision, not the mutable registration ID,
     * slug, current draftVersion counter alone or timestamp. The caller must obtain the current
     * revision and active TEST registration from coordinated authoritative sources.
     */
    record Scope(String organizationId, String workflowId, FormEnvironment environment,
                 String registrationId, String revisionId) {
        Scope {
            requireId(organizationId);
            requireId(workflowId);
            if (environment != FormEnvironment.TEST) {
                throw invalid();
            }
            requireId(registrationId);
            requireId(revisionId);
        }
    }

    /** A null maximum permits Never; external sharing must separately be enabled. */
    record Policy(boolean externalEnabled, Duration maximumLifetime) {
        Policy {
            if (maximumLifetime != null) {
                requireLifetime(maximumLifetime);
            }
        }
    }

    enum ExpiryKind {
        DEFAULT, NEVER, FINITE
    }

    record Expiry(ExpiryKind kind, Duration lifetime) {
        Expiry {
            Objects.requireNonNull(kind);
            if (kind == ExpiryKind.FINITE) {
                requireLifetime(lifetime);
            } else if (lifetime != null) {
                throw invalid();
            }
        }
    }

    /**
     * Persist only these fields; tokenHash is the SHA-256 lookup key for a high-entropy bearer.
     * Neither this record nor its hash is an API response or audit event.
     */
    record Grant(String shareId, Scope scope, String tokenHash, String issuedBy,
                 Instant issuedAt, Instant expiresAt, Instant revokedAt, String revokedBy) {
        Grant {
            requireId(shareId);
            requireId(issuedBy);
            Objects.requireNonNull(scope);
            Objects.requireNonNull(issuedAt);
            if (tokenHash == null || !tokenHash.matches("[0-9a-f]{64}")
                    || (expiresAt != null && !expiresAt.isAfter(issuedAt))
                    || ((revokedAt == null) != (revokedBy == null))
                    || (revokedAt != null && revokedAt.isBefore(issuedAt))) {
                throw invalid();
            }
            if (revokedBy != null) {
                requireId(revokedBy);
            }
        }

        @Override
        public String toString() {
            return "TestFormShareGrant[redacted]";
        }
    }

    /** Return the bearer once, only after grant and audit commit. Never log this object. */
    record Issued(Grant grant, String bearer) {
        @Override
        public String toString() {
            return "IssuedTestFormShare[redacted]";
        }
    }

    enum AuditAction {
        TEST_FORM_SHARE_ISSUED, TEST_FORM_SHARE_REVOKED
    }

    /** Audit metadata only. No secret, hash, URL, form answers or draft payload. */
    record AuditMetadata(AuditAction action, String shareId, Scope scope,
                         String actorId, Instant at, Instant expiresAt) {}

    static Issued issue(Scope scope, Policy policy, Expiry requested, String actorId, Instant now) {
        Objects.requireNonNull(scope);
        requireId(actorId);
        Objects.requireNonNull(policy);
        Objects.requireNonNull(requested);
        if (!policy.externalEnabled()) {
            throw invalid();
        }
        // Persistence operates at millisecond precision or better; use an exact whole-second
        // decision timestamp to avoid rounding an expiry outward on a database round trip.
        Instant issuedAt = Objects.requireNonNull(now).truncatedTo(ChronoUnit.SECONDS);
        Duration maximum = policy.maximumLifetime();
        Duration lifetime = switch (requested.kind()) {
            case DEFAULT -> maximum;
            case NEVER -> {
                if (maximum != null) {
                    throw invalid();
                }
                yield null;
            }
            case FINITE -> requested.lifetime();
        };
        if (maximum != null && lifetime != null && lifetime.compareTo(maximum) > 0) {
            throw invalid();
        }
        Instant expiry = lifetime == null ? null : addLifetime(issuedAt, lifetime);
        byte[] secret = new byte[ENTROPY_BYTES];
        RANDOM.nextBytes(secret);
        try {
            String bearer = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
            Grant grant = new Grant(UUID.randomUUID().toString(), scope, digest(secret), actorId,
                    issuedAt, expiry, null, null);
            return new Issued(grant, bearer);
        } finally {
            Arrays.fill(secret, (byte) 0);
        }
    }

    /** Hash for the scoped repository lookup, returning null for any malformed bearer. */
    static String lookupHash(String bearer) {
        if (bearer == null || bearer.length() != TOKEN_LENGTH) {
            return null;
        }
        byte[] bytes;
        try {
            bytes = Base64.getUrlDecoder().decode(bearer);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
        try {
            if (bytes.length != ENTROPY_BYTES
                    || !bearer.equals(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes))) {
                return null;
            }
            return digest(bytes);
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    /**
     * Pure predicate only, not authorization. Pass the current active TEST scope and freshly
     * resolved org policy; missing/stale authority must be denied before calling this predicate.
     * Shortening a tenant policy can immediately invalidate old Never or overlong grants.
     */
    static boolean matches(Grant grant, String bearer, Scope current, Policy policy, Instant now) {
        if (grant == null || current == null || policy == null || now == null
                || !policy.externalEnabled() || !grant.scope().equals(current)
                || grant.revokedAt() != null || now.isBefore(grant.issuedAt())
                || (grant.expiresAt() != null && !now.isBefore(grant.expiresAt()))) {
            return false;
        }
        Duration maximum = policy.maximumLifetime();
        if (maximum != null && (grant.expiresAt() == null
                || Duration.between(grant.issuedAt(), grant.expiresAt()).compareTo(maximum) > 0)) {
            return false;
        }
        String hash = lookupHash(bearer);
        return hash != null && MessageDigest.isEqual(
                HexFormat.of().parseHex(grant.tokenHash()), HexFormat.of().parseHex(hash));
    }

    /**
     * Immutable revocation transition. Caller resolves a current authorized actor, locates the
     * exact share in the active tenant, and atomically CASes grant state with its audit event.
     * Revoked grants are never restored.
     */
    static Grant revoke(Grant grant, String organizationId, String actorId, Instant now) {
        requireId(actorId);
        if (grant == null || !grant.scope().organizationId().equals(organizationId)
                || now == null || now.isBefore(grant.issuedAt())) {
            throw invalid();
        }
        if (grant.revokedAt() != null) {
            return grant;
        }
        return new Grant(grant.shareId(), grant.scope(), grant.tokenHash(), grant.issuedBy(),
                grant.issuedAt(), grant.expiresAt(), now.truncatedTo(ChronoUnit.SECONDS), actorId);
    }

    static AuditMetadata issuanceMetadata(Grant grant) {
        return new AuditMetadata(AuditAction.TEST_FORM_SHARE_ISSUED, grant.shareId(), grant.scope(),
                grant.issuedBy(), grant.issuedAt(), grant.expiresAt());
    }

    static AuditMetadata revocationMetadata(Grant grant) {
        if (grant.revokedAt() == null) {
            throw invalid();
        }
        return new AuditMetadata(AuditAction.TEST_FORM_SHARE_REVOKED, grant.shareId(), grant.scope(),
                grant.revokedBy(), grant.revokedAt(), grant.expiresAt());
    }

    private static Instant addLifetime(Instant issuedAt, Duration lifetime) {
        try {
            Instant expiry = issuedAt.plus(lifetime);
            expiry.toEpochMilli(); // Mongo BSON Date uses signed 64-bit milliseconds.
            return expiry;
        } catch (DateTimeException | ArithmeticException ignored) {
            throw invalid();
        }
    }

    private static String digest(byte[] secret) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret));
        } catch (NoSuchAlgorithmException ignored) {
            throw new IllegalStateException("Share token hashing unavailable");
        }
    }

    private static void requireLifetime(Duration value) {
        if (value == null || value.isNegative() || value.isZero() || value.getNano() != 0) {
            throw invalid();
        }
    }

    private static void requireId(String value) {
        if (value == null || value.isBlank()) {
            throw invalid();
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid TEST form share");
    }
}
