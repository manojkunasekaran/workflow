package com.app.crypto.payload;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import static com.app.crypto.payload.ClassifiedPayloadProtection.*;

/**
 * In-process staging artifact from the classified sealing operation, never
 * deserialized from untrusted bytes. The factory proves envelope creation,
 * not that the caller executed an authorized business operation. Trust the
 * producer only through separately verified wiring and durable prepare/fence.
 */
public final class NativeHashResult {
    private final Identity identity;
    private final Envelope envelope;

    private NativeHashResult(Identity identity, Envelope envelope) {
        this.identity = identity;
        this.envelope = envelope;
    }

    public Identity identity() { return identity; }
    public Envelope envelope() { return envelope; }
    @Override public String toString() { return "NativeHashResult[redacted]"; }

    /**
     * Exact typed source and occurrence context. Colon delimiter excluded from
     * all opaque identifiers, decimal fields canonical. The identity digest
     * is metadata only, not a result digest or authentication credential.
     */
    public record Identity(String organizationId, String definitionId, int version, String snapshotId,
                           String rootExecutionId, String taskRef, long ordinal, long wakeGeneration, long fence) {
        public Identity {
            if (!opaque(organizationId) || !opaque(definitionId) || version < 1 || !opaque(snapshotId)
                    || !opaque(rootExecutionId) || !opaque(taskRef) || ordinal < 0 || ordinal >= 64
                    || wakeGeneration != 0 || fence != 1) throw unavailable();
        }
        public Context context() {
            try {
                String canonical = String.join(":", "native-sha256-occurrence-v1", organizationId, definitionId,
                        Integer.toString(version), snapshotId, rootExecutionId, taskRef, Long.toString(ordinal),
                        Long.toString(wakeGeneration), Long.toString(fence));
                String resource = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(canonical.getBytes(StandardCharsets.US_ASCII)));
                return new Context(organizationId, ResourceKind.TASK_ATTEMPT, resource, version,
                        "native-sha256-result-v1", Classification.CLASSIFIED_WORKFLOW_DATA, Purpose.WORKFLOW_RECOVERY);
            } catch (Exception ignored) {
                throw unavailable();
            }
        }
        @Override public String toString() { return "NativeResultIdentity[redacted]"; }
    }

    /** Seal only the closed native operation's exact 64 lowercase ASCII hex result format. */
    public static NativeHashResult seal(ClassifiedPayloadProtection protection, Identity identity, byte[] result) {
        byte[] copy = null;
        try {
            if (protection == null || identity == null || result == null || result.length != 64) throw unavailable();
            copy = result.clone();
            for (byte b : copy) if (!(b >= '0' && b <= '9') && !(b >= 'a' && b <= 'f')) throw unavailable();
            Envelope envelope = protection.seal(identity.context(), copy);
            if (envelope.formatVersion() != 1 || envelope.ciphertext().length != 80) throw unavailable();
            return new NativeHashResult(identity, envelope);
        } catch (Exception ignored) {
            throw unavailable();
        } finally {
            if (copy != null) java.util.Arrays.fill(copy, (byte) 0);
        }
    }

    private static boolean opaque(String value) { return value != null && value.matches("[A-Za-z0-9_-]{1,128}"); }
    private static IllegalStateException unavailable() { return new IllegalStateException("Native protected result unavailable"); }
}
