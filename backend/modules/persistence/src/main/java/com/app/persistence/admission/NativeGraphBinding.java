package com.app.persistence.admission;

import com.app.common.entity.WorkflowVersion;
import com.app.common.graph.DurableLinearGraphValidator;
import com.app.common.graph.DurableLinearGraphValidator.Pin;
import com.app.common.model.task.parameters.DataTransformTaskParameters;
import org.bson.Document;
import org.bson.types.ObjectId;

import java.util.ArrayList;
import java.util.Objects;
import java.util.Optional;

/** Exact keyed native graph identity shared by admission, claim and terminal verification. */
final class NativeGraphBinding {
    static final String SCHEMA = "NATIVE_LITERAL_HMAC_V1";
    private static final String PROTOCOL = "admittedGraphProtocol";
    private static final String SNAPSHOT = "admittedSnapshotId";
    private static final String DIGEST = "admittedSourceDigest";

    record Binding(String snapshotId, String digest) {
        Binding {
            if (!canonical(snapshotId) || digest == null || !digest.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("Invalid native graph identity");
        }

        /** Write only to a new row; no code path may overwrite an admitted identity. */
        Document stamp(Document row) {
            Objects.requireNonNull(row);
            if (row.containsKey(PROTOCOL) || row.containsKey(SNAPSHOT) || row.containsKey(DIGEST))
                throw new IllegalStateException("Native graph identity already present");
            return row.append(PROTOCOL, 1).append(SNAPSHOT, snapshotId).append(DIGEST, digest);
        }

        boolean matches(Document row) {
            return row != null && Integer.valueOf(1).equals(row.get(PROTOCOL))
                    && snapshotId.equals(row.get(SNAPSHOT)) && digest.equals(row.get(DIGEST));
        }

        @Override public String toString() { return "NativeGraphBinding[redacted]"; }
    }

    private NativeGraphBinding() {}

    /**
     * Use only an exclusively owned, strictly mapped immutable snapshot from the
     * same client's verified resolver. The domain/length-prefixed HMAC encoding
     * is identical to the original native worker digest. No literal is stored.
     */
    static Optional<Binding> fromSnapshot(AdmissionHmac hmac, Pin pin, WorkflowVersion snapshot) {
        Objects.requireNonNull(hmac);
        if (DurableLinearGraphValidator.validate(pin, snapshot).isEmpty()) return Optional.empty();
        var parts = new ArrayList<String>();
        parts.add("native-immutable-literal-graph-v1");
        parts.add(pin.organizationId());
        parts.add(pin.definitionId());
        parts.add(Integer.toString(pin.version()));
        parts.add(snapshot.getId());
        for (var task : snapshot.getTasks()) {
            var parameters = (DataTransformTaskParameters) task.getParameters();
            parts.add(task.getTaskId());
            parts.add(task.getNextTaskId() == null ? "" : task.getNextTaskId());
            parts.add("DATA_TRANSFORM");
            parts.add("CALCULATE_HASH");
            parts.add("SHA-256");
            parts.add((String) parameters.getInputData());
        }
        return Optional.of(new Binding(snapshot.getId(), hmac.digest(parts.toArray(String[]::new))));
    }

    static Optional<Binding> readPair(Document root, Document ledger) {
        if (root == null || !Integer.valueOf(1).equals(root.get(PROTOCOL))
                || !(root.get(SNAPSHOT) instanceof String snapshot) || !canonical(snapshot)
                || !(root.get(DIGEST) instanceof String digest) || !digest.matches("[0-9a-f]{64}"))
            return Optional.empty();
        var binding = new Binding(snapshot, digest);
        return binding.matches(ledger) ? Optional.of(binding) : Optional.empty();
    }

    private static boolean canonical(String value) {
        return value != null && value.matches("[A-Za-z0-9_-]{1,128}")
                && (!ObjectId.isValid(value) || value.equals(new ObjectId(value).toHexString()));
    }
}
