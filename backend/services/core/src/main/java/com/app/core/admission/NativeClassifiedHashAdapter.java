package com.app.core.admission;

import com.app.common.entity.WorkflowVersion;
import com.app.common.graph.DurableLinearGraphValidator;
import com.app.common.graph.DurableLinearGraphValidator.Pin;
import com.app.common.model.task.parameters.DataTransformTaskParameters;
import com.app.common.util.DataTransformUtils;
import com.app.crypto.payload.ClassifiedPayloadProtection;
import com.app.crypto.payload.ClassifiedPayloadProtection.Context;
import com.app.crypto.payload.NativeHashResult;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;


/**
 * Dormant staged native operation, not a worker, admission or terminal authority.
 * Caller owns an independently resolved, immutable published snapshot and exact
 * durable PREPARED occurrence. Neither input may be constructed from request or
 * broker-supplied arbitrary parameter values. No Spring component or live route.
 */
final class NativeClassifiedHashAdapter {
    private final ClassifiedPayloadProtection protection;

    NativeClassifiedHashAdapter(ClassifiedPayloadProtection protection) {
        this.protection = Objects.requireNonNull(protection);
    }

    /**
     * Exact stable durable source identity; no raw input, result or free-form data.
     * Generation zero/fence one only, matching the current staged checkpoint subset.
     * This is not a capability token; caller must independently prove prepare and lease.
     */
    record PreparedOccurrence(Pin pin, String snapshotId, String rootExecutionId, String taskRef,
                              long ordinal, long wakeGeneration, long workerFence) {
        PreparedOccurrence {
            if (pin == null || !opaque(snapshotId) || !opaque(rootExecutionId) || !opaque(taskRef)
                    || ordinal < 0 || ordinal >= DurableLinearGraphValidator.MAX_STEPS
                    || wakeGeneration != 0 || workerFence != 1) throw unavailable();
        }

        @Override public String toString() { return "PreparedNativeOccurrence[redacted]"; }
    }

    /**
     * Evaluate only the exact mapped native operation with the established utility.
     * Result is the 64 lowercase ASCII hex bytes (not a JSON string/map), encrypted
     * under the independently reconstructed attempt context. No raw result returned.
     * This method does NOT commit ciphertext, cursor, journal or terminal status.
     */
    NativeHashResult sealResult(PreparedOccurrence occurrence, WorkflowVersion snapshot) {
        byte[] plaintext = null;
        try {
            if (occurrence == null || snapshot == null || !occurrence.snapshotId().equals(snapshot.getId()))
                throw unavailable();
            var plan = DurableLinearGraphValidator.validate(occurrence.pin(), snapshot).orElseThrow();
            int ordinal = Math.toIntExact(occurrence.ordinal());
            if (ordinal >= plan.orderedTaskIds().size()
                    || !occurrence.taskRef().equals(plan.orderedTaskIds().get(ordinal))) throw unavailable();

            // The mapped version is exclusively owned by this invocation, not a
            // mutable editor or externally shared entity. The validator proves
            // parameter type, exact algorithm and bounded literal without expressions.
            var parameters = (DataTransformTaskParameters) snapshot.getTasks().get(ordinal).getParameters();
            Object result = DataTransformUtils.calculateStringHash(parameters.getInputData(), "SHA-256");
            if (!(result instanceof String digest) || !digest.matches("[0-9a-f]{64}")) throw unavailable();
            plaintext = digest.getBytes(StandardCharsets.US_ASCII);
            return NativeHashResult.seal(protection, identityFor(occurrence), plaintext);
        } catch (Exception ignored) {
            // Never include source data, raw digest, provider or parser errors.
            throw unavailable();
        } finally {
            if (plaintext != null) Arrays.fill(plaintext, (byte) 0);
        }
    }

    static Context contextFor(PreparedOccurrence occurrence) { return identityFor(occurrence).context(); }

    private static NativeHashResult.Identity identityFor(PreparedOccurrence occurrence) {
        if (occurrence == null) throw unavailable();
        Pin pin = occurrence.pin();
        return new NativeHashResult.Identity(pin.organizationId(), pin.definitionId(), pin.version(),
                occurrence.snapshotId(), occurrence.rootExecutionId(), occurrence.taskRef(), occurrence.ordinal(),
                occurrence.wakeGeneration(), occurrence.workerFence());
    }

    private static boolean opaque(String value) { return value != null && value.matches("[A-Za-z0-9_-]{1,128}"); }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("Native protected result unavailable");
    }
}
