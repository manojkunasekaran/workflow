package com.app.crypto.payload;

import java.time.Duration;
import java.time.Instant;
import java.util.regex.Pattern;

import static com.app.crypto.payload.ClassifiedPayloadProtection.*;

/**
 * Dormant, side-effect-free eligibility rules for separately retained payloads.
 * Facts MUST come from current, trusted tenant-scoped storage, not a request.
 * An eligible result is never authorization or proof of durable audit.
 */
public final class ClassifiedPayloadLifecycle {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");

    private ClassifiedPayloadLifecycle() {}

    public enum Operation { SEAL, OPEN, PURGE }
    public enum PayloadState { PENDING_CAPTURE, STORED, PURGED }
    public enum KeyState { CURRENT, DECRYPT_ONLY, REVOKED }
    public enum Decision { DENIED, ELIGIBLE_FOR_FENCED_OPERATION }

    /** Deployment-authorized retention ceilings; no implicit capture defaults. */
    public record RetentionLimits(Duration recovery, Duration diagnostic) {
        public RetentionLimits {
            if (!positive(recovery) || !positive(diagnostic) || diagnostic.compareTo(recovery) > 0) {
                throw invalid();
            }
        }

        private Duration ceiling(Purpose purpose) {
            return purpose == Purpose.WORKFLOW_RECOVERY ? recovery : diagnostic;
        }
    }

    /** Metadata only: never plaintext, envelope bytes, raw request or free text. */
    public record PayloadMetadata(Context context, String keyVersion, Instant createdAt, Instant expiresAt,
                                  PayloadState state, boolean legalHold, long revision) {
        public PayloadMetadata {
            if (context == null || !id(keyVersion) || createdAt == null || expiresAt == null
                    || !expiresAt.isAfter(createdAt) || state == null || revision < 1) throw invalid();
        }

        @Override public String toString() { return "PayloadMetadata[redacted]"; }
    }

    /** Exact scoped immutable key version; a provider must independently enforce state. */
    public record KeyMetadata(String tenantId, Purpose purpose, String version, KeyState state, long revision) {
        public KeyMetadata {
            if (!id(tenantId) || purpose == null || !id(version) || state == null || revision < 1) throw invalid();
        }

        @Override public String toString() { return "KeyMetadata[redacted]"; }
    }

    /** One exact operation, actor and resource grant. Not a bearer token. */
    public record Grant(String actorId, Context context, Operation operation, Instant validUntil,
                        long authorityRevision, boolean revoked) {
        public Grant {
            if (!id(actorId) || context == null || operation == null || validUntil == null
                    || authorityRevision < 1) throw invalid();
        }

        @Override public String toString() { return "PayloadGrant[redacted]"; }
    }

    /** Stable checked request. The authoritative store must fence all revisions. */
    public record Intent(String actorId, Context context, Operation operation, long authorityRevision,
                         long payloadRevision, long keyRevision) {
        public Intent {
            if (!id(actorId) || context == null || operation == null || authorityRevision < 1
                    || payloadRevision < 1 || keyRevision < 0) throw invalid();
        }

        @Override public String toString() { return "PayloadIntent[redacted]"; }
    }

    /**
     * Eligibility ONLY. In particular, stale snapshots can pass unless an adapter
     * establishes the current authority revision and atomic operation fence.
     * Purge intentionally does not require a functioning key provider or a valid
     * capture classification: expired material must remain deletable.
     * Never pass a result straight to ClassifiedPayloadProtection.AccessPolicy.
     */
    public static Decision evaluate(Intent intent, Grant grant, PayloadMetadata payload, KeyMetadata key,
                                    RetentionLimits limits, Instant now) {
        if (intent == null || grant == null || payload == null || limits == null || now == null
                || grant.revoked() || !now.isBefore(grant.validUntil())
                || !intent.actorId().equals(grant.actorId())
                || !intent.context().equals(grant.context())
                || !intent.context().equals(payload.context())
                || intent.operation() != grant.operation()
                || intent.authorityRevision() != grant.authorityRevision()
                || intent.payloadRevision() != payload.revision()
                || now.isBefore(payload.createdAt())
                || payload.state() == PayloadState.PURGED) return Decision.DENIED;

        if (intent.operation() == Operation.PURGE) {
            // No unwrap, re-encryption or key lookup needed. Hold and terminal
            // tombstone state must be fenced alongside the deletion.
            return !payload.legalHold() && !now.isBefore(payload.expiresAt())
                    ? Decision.ELIGIBLE_FOR_FENCED_OPERATION : Decision.DENIED;
        }

        Context context = payload.context();
        boolean recovery = context.purpose() == Purpose.WORKFLOW_RECOVERY
                && context.classification() == Classification.CLASSIFIED_WORKFLOW_DATA
                && context.resourceKind() != ResourceKind.REQUEST_DIAGNOSTIC;
        boolean diagnostic = context.purpose() == Purpose.SHORT_LIVED_DIAGNOSTIC
                && context.classification() == Classification.SANITIZED_DIAGNOSTIC;
        if (!(recovery || diagnostic) || !now.isBefore(payload.expiresAt())
                || Duration.between(payload.createdAt(), payload.expiresAt()).compareTo(limits.ceiling(context.purpose())) > 0
                || key == null || !context.tenantId().equals(key.tenantId())
                || context.purpose() != key.purpose() || !payload.keyVersion().equals(key.version())
                || intent.keyRevision() != key.revision() || key.state() == KeyState.REVOKED) return Decision.DENIED;

        boolean eligible = switch (intent.operation()) {
            case SEAL -> payload.state() == PayloadState.PENDING_CAPTURE && key.state() == KeyState.CURRENT;
            case OPEN -> payload.state() == PayloadState.STORED;
            case PURGE -> false; // handled above
        };
        return eligible ? Decision.ELIGIBLE_FOR_FENCED_OPERATION : Decision.DENIED;
    }

    private static boolean positive(Duration duration) {
        return duration != null && !duration.isZero() && !duration.isNegative();
    }

    private static boolean id(String value) {
        return value != null && ID.matcher(value).matches();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid protected payload metadata");
    }
}
