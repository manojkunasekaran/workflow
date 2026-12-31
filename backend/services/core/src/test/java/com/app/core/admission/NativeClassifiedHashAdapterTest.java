package com.app.core.admission;

import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.graph.DurableLinearGraphValidator.Pin;
import com.app.common.model.task.TaskType;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.task.parameters.DataTransformTaskParameters;
import com.app.common.model.task.parameters.TransformOperation;
import com.app.crypto.payload.ClassifiedPayloadProtection;
import com.app.crypto.payload.ClassifiedPayloadProtection.*;
import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.app.core.admission.NativeClassifiedHashAdapter.*;
import static org.junit.jupiter.api.Assertions.*;

class NativeClassifiedHashAdapterTest {
    static final Pin PIN = new Pin("org-1", "workflow-1", 2);
    static final PreparedOccurrence ATTEMPT = new PreparedOccurrence(PIN, "snapshot-2", "run-1", "task-1", 0, 0, 1);
    static final String KNOWN = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    @Test void actualNativeSha256MatchesKnownAndOnlyCiphertextLeavesAdapter() throws Exception {
        FixtureKeys keys = new FixtureKeys();
        ClassifiedPayloadProtection protection = enabled(keys);
        Envelope e = new NativeClassifiedHashAdapter(protection).sealResult(ATTEMPT, graph("abc")).envelope();
        byte[] actual = protection.open(contextFor(ATTEMPT), e);
        try {
            assertEquals(KNOWN, new String(actual, StandardCharsets.US_ASCII));
            assertEquals(80, e.ciphertext().length);
            assertFalse(Arrays.equals(actual, e.ciphertext()));
            assertFalse(e.toString().contains(KNOWN));
            assertFalse(ATTEMPT.toString().contains("run-1"));
        } finally { Arrays.fill(actual, (byte) 0); }
    }

    @Test void exactTenantSourceVersionAndTaskOrdinalAreRequiredBeforeAnyKeyUse() throws Exception {
        FixtureKeys keys = new FixtureKeys();
        var adapter = new NativeClassifiedHashAdapter(enabled(keys));
        for (PreparedOccurrence bad : List.of(
                new PreparedOccurrence(new Pin("org-2", "workflow-1", 2), "snapshot-2", "run-1", "task-1", 0, 0, 1),
                new PreparedOccurrence(new Pin("org-1", "workflow-2", 2), "snapshot-2", "run-1", "task-1", 0, 0, 1),
                new PreparedOccurrence(new Pin("org-1", "workflow-1", 3), "snapshot-2", "run-1", "task-1", 0, 0, 1),
                new PreparedOccurrence(PIN, "snapshot-3", "run-1", "task-1", 0, 0, 1),
                new PreparedOccurrence(PIN, "snapshot-2", "run-1", "task-2", 0, 0, 1),
                new PreparedOccurrence(PIN, "snapshot-2", "run-1", "task-1", 1, 0, 1)
        )) denied(() -> adapter.sealResult(bad, graph("abc")));
        WorkflowVersion backup = graph("abc");
        backup.setSnapshotType(WorkflowVersionSnapshotType.PRE_RESTORE_BACKUP);
        denied(() -> adapter.sealResult(ATTEMPT, backup));
        assertEquals(0, keys.calls);
    }

    @Test void graphBoundsInterpolationUnknownAlgorithmAndNonStringFailClosed() throws Exception {
        FixtureKeys keys = new FixtureKeys();
        var adapter = new NativeClassifiedHashAdapter(enabled(keys));
        for (Object bad : List.of("","{{expr}}","é".repeat(513),String.valueOf((char) 0xD800),42)) {
            denied(() -> adapter.sealResult(ATTEMPT, graph(bad)));
        }
        WorkflowVersion md5 = graph("abc");
        ((DataTransformTaskParameters) md5.getTasks().getFirst().getParameters()).setExpression("MD5");
        denied(() -> adapter.sealResult(ATTEMPT, md5));
        assertEquals(0, keys.calls);
        assertNotNull(adapter.sealResult(ATTEMPT, graph("é".repeat(512))));
    }

    @Test void envelopeCannotBeRelabelledForForeignRunVersionOrTask() throws Exception {
        FixtureKeys keys = new FixtureKeys();
        var protection = enabled(keys);
        Envelope e = new NativeClassifiedHashAdapter(protection).sealResult(ATTEMPT, graph("abc")).envelope();
        for (PreparedOccurrence bad : List.of(
                new PreparedOccurrence(new Pin("org-2", "workflow-1", 2), "snapshot-2", "run-1", "task-1", 0, 0, 1),
                new PreparedOccurrence(new Pin("org-1", "workflow-2", 2), "snapshot-2", "run-1", "task-1", 0, 0, 1),
                new PreparedOccurrence(new Pin("org-1", "workflow-1", 3), "snapshot-3", "run-1", "task-1", 0, 0, 1),
                new PreparedOccurrence(PIN, "snapshot-other", "run-1", "task-1", 0, 0, 1),
                new PreparedOccurrence(PIN, "snapshot-2", "run-2", "task-1", 0, 0, 1),
                new PreparedOccurrence(PIN, "snapshot-2", "run-1", "task-2", 0, 0, 1),
                new PreparedOccurrence(PIN, "snapshot-2", "run-1", "task-1", 1, 0, 1)
        )) assertThrows(ProtectionException.class, () -> protection.open(contextFor(bad), e));
        byte[] changed = e.ciphertext(); changed[0] ^= 1;
        Envelope tampered = new Envelope(e.formatVersion(), e.keyVersion(), e.wrappedDataKey(), e.nonce(), changed);
        assertThrows(ProtectionException.class, () -> protection.open(contextFor(ATTEMPT), tampered));
    }

    @Test void defaultDeniesAndRevocationBlocksRevealBeforeUnwrap() throws Exception {
        FixtureKeys keys = new FixtureKeys();
        var defaults = new NativeClassifiedHashAdapter(new ClassifiedPayloadProtection(keys));
        denied(() -> defaults.sealResult(ATTEMPT, graph("abc")));
        assertEquals(0, keys.calls);
        AtomicBoolean authorized = new AtomicBoolean(true);
        var protection = new ClassifiedPayloadProtection(keys,
                (action, ctx) -> authorized.get() && ctx.equals(contextFor(ATTEMPT)), 128);
        Envelope e = new NativeClassifiedHashAdapter(protection).sealResult(ATTEMPT, graph("abc")).envelope();
        authorized.set(false);
        int before = keys.calls;
        assertThrows(ProtectionException.class, () -> protection.open(contextFor(ATTEMPT), e));
        assertEquals(before, keys.calls);
        // A provider can also revoke the exact version independently of policy.
        authorized.set(true);
        keys.revoked = true;
        assertThrows(ProtectionException.class, () -> protection.open(contextFor(ATTEMPT), e));
    }

    private static ClassifiedPayloadProtection enabled(FixtureKeys keys) {
        // Deliberately permissive synthetic fixture to isolate AEAD identity binding.
        // NOT production authorization or managed provider.
        return new ClassifiedPayloadProtection(keys, (action, context) -> true, 128);
    }

    private static WorkflowVersion graph(Object literal) {
        var task = new WorkflowTask();
        task.setTaskId("task-1");
        task.setType(TaskType.DATA_TRANSFORM);
        var params = new DataTransformTaskParameters();
        params.setOperation(TransformOperation.CALCULATE_HASH);
        params.setExpression("SHA-256");
        params.setInputData(literal);
        task.setParameters(params);
        return WorkflowVersion.builder().id("snapshot-2").organizationId("org-1")
                .workflowDefinitionId("workflow-1").version(2).snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .tasks(List.of(task)).build();
    }

    private static void denied(Runnable call) {
        var exception = assertThrows(IllegalStateException.class, call::run);
        assertEquals("Native protected result unavailable", exception.getMessage());
        assertNull(exception.getCause());
    }

    /** Actual fixture-only JCA authenticated wrapping under a freshly generated local KEK. */
    private static final class FixtureKeys implements ManagedKeyProvider {
        private final SecretKey kek;
        private final SecureRandom random = new SecureRandom();
        private int calls;
        private boolean revoked;

        FixtureKeys() throws GeneralSecurityException {
            KeyGenerator generator = KeyGenerator.getInstance("AES");
            generator.init(256);
            kek = generator.generateKey();
        }

        public String currentKeyVersion(Context ctx) throws GeneralSecurityException {
            calls++;
            if (revoked) throw new GeneralSecurityException();
            return "fixture-key-v1";
        }

        public byte[] wrapDataKey(Context ctx, String version, byte[] dek, byte[] aad) throws GeneralSecurityException {
            calls++;
            require(version);
            byte[] nonce = new byte[12];
            random.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, kek, new GCMParameterSpec(128, nonce));
            cipher.updateAAD(aad);
            byte[] wrapped = cipher.doFinal(dek);
            byte[] out = Arrays.copyOf(nonce, nonce.length + wrapped.length);
            System.arraycopy(wrapped, 0, out, nonce.length, wrapped.length);
            return out;
        }

        public byte[] unwrapDataKey(Context ctx, String version, byte[] wrapped, byte[] aad) throws GeneralSecurityException {
            calls++;
            require(version);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, kek, new GCMParameterSpec(128, wrapped, 0, 12));
            cipher.updateAAD(aad);
            return cipher.doFinal(wrapped, 12, wrapped.length - 12);
        }

        private void require(String version) throws GeneralSecurityException {
            if (revoked || !"fixture-key-v1".equals(version)) throw new GeneralSecurityException();
        }
    }
}
