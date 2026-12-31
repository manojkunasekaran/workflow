package com.app.crypto.payload;

import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static com.app.crypto.payload.ClassifiedPayloadProtection.*;
import static org.junit.jupiter.api.Assertions.*;

class ClassifiedPayloadProtectionTest {

    private static final Context CONTEXT = new Context("org-A", ResourceKind.TASK_ATTEMPT,
            "task-9", 7L, "payload-2", Classification.CLASSIFIED_WORKFLOW_DATA, Purpose.WORKFLOW_RECOVERY);
    private static final byte[] DATA = "synthetic-workflow-value".getBytes(StandardCharsets.UTF_8);
    private static final AccessPolicy APPROVED_FIXTURE = (action, context) -> true;

    @Test
    void defaultIsMetadataOnlyAndNeverConsultsKeyProvider() {
        SyntheticKeys keys = new SyntheticKeys();
        ClassifiedPayloadProtection defaults = new ClassifiedPayloadProtection(keys);
        assertDenied(() -> defaults.seal(CONTEXT, DATA));
        assertEquals(0, keys.totalCalls());
        Envelope envelope = enabled(keys).seal(CONTEXT, DATA);
        int calls = keys.totalCalls();
        assertDenied(() -> defaults.open(CONTEXT, envelope));
        assertEquals(calls, keys.totalCalls());
    }

    @Test
    void writeAndReadPermissionsAreIndependentAndDeniedAccessNeverUnwraps() {
        SyntheticKeys keys = new SyntheticKeys();
        ClassifiedPayloadProtection writeOnly = new ClassifiedPayloadProtection(keys,
                (action, context) -> action == Action.SEAL && CONTEXT.equals(context), 128);
        Envelope envelope = writeOnly.seal(CONTEXT, DATA);
        int unwrapCalls = keys.unwrapCalls;
        assertDenied(() -> writeOnly.open(CONTEXT, envelope));
        assertEquals(unwrapCalls, keys.unwrapCalls);

        ClassifiedPayloadProtection readOnly = new ClassifiedPayloadProtection(keys,
                (action, context) -> action == Action.OPEN && CONTEXT.equals(context), 128);
        assertArrayEquals(DATA, readOnly.open(CONTEXT, envelope));
        int calls = keys.totalCalls();
        assertDenied(() -> readOnly.seal(CONTEXT, DATA));
        assertEquals(calls, keys.totalCalls());
    }

    @Test
    void neverAcceptAuthenticationSecretsUnclassifiedOrRawRequestRecoveryEvenWithPermissivePolicy() {
        SyntheticKeys keys = new SyntheticKeys();
        ClassifiedPayloadProtection service = enabled(keys);
        Envelope existing = service.seal(CONTEXT, DATA);
        int callsBeforeDenials = keys.totalCalls();
        for (Classification forbidden : new Classification[]{
                Classification.AUTHENTICATION_SECRET, Classification.UNCLASSIFIED}) {
            for (Purpose purpose : Purpose.values()) {
                Context rejected = context("org-A", ResourceKind.TASK_ATTEMPT, "task-9", 7L,
                        "payload-2", forbidden, purpose);
                assertDenied(() -> service.seal(rejected, DATA));
                assertDenied(() -> service.open(rejected, existing));
            }
        }
        assertDenied(() -> service.seal(context("org-A", ResourceKind.REQUEST_DIAGNOSTIC,
                "req-7", 7L, "payload-2", Classification.CLASSIFIED_WORKFLOW_DATA,
                Purpose.WORKFLOW_RECOVERY), DATA));
        assertDenied(() -> service.seal(context("org-A", ResourceKind.TASK_ATTEMPT,
                "task-9", 7L, "payload-2", Classification.SANITIZED_DIAGNOSTIC,
                Purpose.WORKFLOW_RECOVERY), DATA));
        assertDenied(() -> service.seal(context("org-A", ResourceKind.TASK_ATTEMPT,
                "task-9", 7L, "payload-2", Classification.CLASSIFIED_WORKFLOW_DATA,
                Purpose.SHORT_LIVED_DIAGNOSTIC), DATA));
        assertEquals(callsBeforeDenials, keys.totalCalls());
    }

    @Test
    void actualAesGcmRoundTripAndEnvelopeArraysAreDefensiveWithRedactedDiagnostics() {
        SyntheticKeys keys = new SyntheticKeys();
        ClassifiedPayloadProtection service = enabled(keys);
        Envelope sealed = service.seal(CONTEXT, DATA);
        assertEquals(1, sealed.formatVersion());
        assertEquals("key-v1", sealed.keyVersion());
        assertEquals(12, sealed.nonce().length);
        assertEquals(DATA.length + 16, sealed.ciphertext().length);
        assertArrayEquals(DATA, service.open(CONTEXT, sealed));
        assertEquals(CONTEXT, keys.lastWrapContext);
        assertEquals(CONTEXT, keys.lastUnwrapContext);

        byte[] wrapped = sealed.wrappedDataKey();
        byte[] nonce = sealed.nonce();
        byte[] cipher = sealed.ciphertext();
        Envelope rebuilt = new Envelope(1, sealed.keyVersion(), wrapped, nonce, cipher);
        Arrays.fill(wrapped, (byte) 0);
        Arrays.fill(nonce, (byte) 0);
        Arrays.fill(cipher, (byte) 0);
        Arrays.fill(rebuilt.wrappedDataKey(), (byte) 0);
        Arrays.fill(rebuilt.nonce(), (byte) 0);
        Arrays.fill(rebuilt.ciphertext(), (byte) 0);
        assertArrayEquals(DATA, service.open(CONTEXT, rebuilt));
        assertFalse(sealed.toString().contains("key-v1"));
        assertFalse(CONTEXT.toString().contains("org-A"));
        assertFalse(CONTEXT.toString().contains("task-9"));

        Context diagnostic = context("org-A", ResourceKind.REQUEST_DIAGNOSTIC, "req-7", 7L,
                "payload-2", Classification.SANITIZED_DIAGNOSTIC, Purpose.SHORT_LIVED_DIAGNOSTIC);
        assertArrayEquals(DATA, service.open(diagnostic, service.seal(diagnostic, DATA)));
        assertEquals(diagnostic, keys.lastWrapContext);
        assertEquals(diagnostic, keys.lastUnwrapContext);
    }

    @Test
    void eachSealGeneratesFreshDataKeyAndNonce() throws GeneralSecurityException {
        SyntheticKeys keys = new SyntheticKeys();
        ClassifiedPayloadProtection service = enabled(keys);
        Set<String> nonces = new HashSet<>();
        Set<String> ciphertexts = new HashSet<>();
        for (int i = 0; i < 32; i++) {
            Envelope envelope = service.seal(CONTEXT, DATA);
            assertTrue(nonces.add(encode(envelope.nonce())));
            assertTrue(ciphertexts.add(encode(envelope.ciphertext())));
            assertArrayEquals(DATA, service.open(CONTEXT, envelope));
        }
        assertEquals(32, keys.dataKeyFingerprints.size());
    }

    @Test
    void ciphertextNonceWrappedDekAndVersionTamperingAreDenied() {
        SyntheticKeys keys = new SyntheticKeys();
        ClassifiedPayloadProtection service = enabled(keys);
        Envelope e = service.seal(CONTEXT, DATA);
        assertDenied(() -> service.open(CONTEXT, new Envelope(1, e.keyVersion(),
                e.wrappedDataKey(), e.nonce(), flipped(e.ciphertext()))));
        assertDenied(() -> service.open(CONTEXT, new Envelope(1, e.keyVersion(),
                e.wrappedDataKey(), flipped(e.nonce()), e.ciphertext())));
        assertDenied(() -> service.open(CONTEXT, new Envelope(1, e.keyVersion(),
                flipped(e.wrappedDataKey()), e.nonce(), e.ciphertext())));
        int calls = keys.totalCalls();
        assertDenied(() -> service.open(CONTEXT, new Envelope(2, e.keyVersion(),
                e.wrappedDataKey(), e.nonce(), e.ciphertext())));
        assertEquals(calls, keys.totalCalls());
        assertDenied(() -> service.open(CONTEXT, new Envelope(1, "missing-version",
                e.wrappedDataKey(), e.nonce(), e.ciphertext())));
    }

    @Test
    void actualContentAeadBindsEveryContextAndKeyIdEvenIfWrappingContextIsIgnored() {
        // Deliberately scope-blind wrapping test double: NOT a compliant provider.
        // This isolates content AEAD from the separate provider wrapping check.
        SyntheticKeys keys = new SyntheticKeys(true);
        keys.versions.put("alias-v2", keys.versions.get("key-v1").clone());
        ClassifiedPayloadProtection service = enabled(keys);
        Envelope e = service.seal(CONTEXT, DATA);
        for (Context changed : new Context[]{
                context("org-B", ResourceKind.TASK_ATTEMPT, "task-9", 7L, "payload-2",
                        Classification.CLASSIFIED_WORKFLOW_DATA, Purpose.WORKFLOW_RECOVERY),
                context("org-A", ResourceKind.ROOT_EXECUTION, "task-9", 7L, "payload-2",
                        Classification.CLASSIFIED_WORKFLOW_DATA, Purpose.WORKFLOW_RECOVERY),
                context("org-A", ResourceKind.TASK_ATTEMPT, "task-8", 7L, "payload-2",
                        Classification.CLASSIFIED_WORKFLOW_DATA, Purpose.WORKFLOW_RECOVERY),
                context("org-A", ResourceKind.TASK_ATTEMPT, "task-9", 8L, "payload-2",
                        Classification.CLASSIFIED_WORKFLOW_DATA, Purpose.WORKFLOW_RECOVERY),
                context("org-A", ResourceKind.TASK_ATTEMPT, "task-9", 7L, "payload-3",
                        Classification.CLASSIFIED_WORKFLOW_DATA, Purpose.WORKFLOW_RECOVERY),
                context("org-A", ResourceKind.TASK_ATTEMPT, "task-9", 7L, "payload-2",
                        Classification.SANITIZED_DIAGNOSTIC, Purpose.SHORT_LIVED_DIAGNOSTIC)}) {
            assertDenied(() -> service.open(changed, e));
        }
        assertDenied(() -> service.open(CONTEXT, new Envelope(1, "alias-v2",
                e.wrappedDataKey(), e.nonce(), e.ciphertext())));
        assertArrayEquals(DATA, service.open(CONTEXT, e));
    }

    @Test
    void contentBindsExactWrappedDekRepresentation() {
        SyntheticKeys keys = new SyntheticKeys();
        ClassifiedPayloadProtection service = enabled(keys);
        Envelope e = service.seal(CONTEXT, DATA);
        // Rewrap the SAME data key legitimately with a different wrapping nonce.
        // Unwrap succeeds but the existing data ciphertext cannot be relabelled:
        // its content AAD binds the original wrapped bytes.
        byte[] originalDek = keys.lastSyntheticDek.clone();
        byte[] rewrapped;
        try {
            rewrapped = keys.wrapDataKey(CONTEXT, e.keyVersion(), originalDek, keys.lastWrappingAad);
        } finally {
            Arrays.fill(originalDek, (byte) 0);
        }
        assertFalse(Arrays.equals(e.wrappedDataKey(), rewrapped));
        assertDenied(() -> service.open(CONTEXT, new Envelope(1, e.keyVersion(),
                rewrapped, e.nonce(), e.ciphertext())));
        assertArrayEquals(DATA, service.open(CONTEXT, e));
    }

    @Test
    void rotationUsesNewKeyVersionOldReadAndFailsClosedWhenOldKeyRemoved() {
        SyntheticKeys keys = new SyntheticKeys();
        ClassifiedPayloadProtection service = enabled(keys);
        Envelope before = service.seal(CONTEXT, DATA);
        keys.addVersion("key-v2");
        keys.active = "key-v2";
        Envelope after = service.seal(CONTEXT, DATA);
        assertEquals("key-v1", before.keyVersion());
        assertEquals("key-v2", after.keyVersion());
        assertArrayEquals(DATA, service.open(CONTEXT, before));
        assertArrayEquals(DATA, service.open(CONTEXT, after));
        keys.versions.remove("key-v1");
        assertDenied(() -> service.open(CONTEXT, before));
        assertEquals("key-v1", keys.lastUnwrapRequested);
        assertArrayEquals(DATA, service.open(CONTEXT, after));
    }

    @Test
    void wrongKeyOrMalformedProviderResponsesFailWithoutChainedSecrets() {
        SyntheticKeys keys = new SyntheticKeys();
        ClassifiedPayloadProtection service = enabled(keys);
        Envelope e = service.seal(CONTEXT, DATA);
        keys.addVersion("key-v1"); // wrong KEK at exact version
        assertDenied(() -> service.open(CONTEXT, e));

        ManagedKeyProvider broken = new ManagedKeyProvider() {
            public String currentKeyVersion(Context context) {
                throw new IllegalStateException("synthetic-provider-secret");
            }
            public byte[] wrapDataKey(Context context, String keyVersion, byte[] dataKey, byte[] wrappingAad) {
                return dataKey.clone(); // not a wrapped DEK (cannot pass size requirements).
            }
            public byte[] unwrapDataKey(Context context, String keyVersion, byte[] wrapped, byte[] wrappingAad) {
                throw new IllegalStateException("synthetic-provider-secret");
            }
        };
        ClassifiedPayloadProtection blocked = new ClassifiedPayloadProtection(broken, APPROVED_FIXTURE, 128);
        assertDenied(() -> blocked.seal(CONTEXT, DATA));
        assertDenied(() -> blocked.open(CONTEXT, e));
        ClassifiedPayloadProtection badPolicy = new ClassifiedPayloadProtection(keys, (action, context) -> {
            throw new IllegalStateException("synthetic-policy-secret");
        }, 128);
        assertDenied(() -> badPolicy.seal(CONTEXT, DATA));
    }

    @Test
    void malformedWrapOrUnwrappedKeyLengthIsRejected() {
        SyntheticKeys valid = new SyntheticKeys();
        Envelope e = enabled(valid).seal(CONTEXT, DATA);
        ManagedKeyProvider invalid = new ManagedKeyProvider() {
            public String currentKeyVersion(Context context) {
                return "key-v1";
            }
            public byte[] wrapDataKey(Context context, String keyVersion, byte[] dataKey, byte[] wrappingAad) {
                return dataKey.clone(); // a broken provider's plaintext instead of authenticated wrapping
            }
            public byte[] unwrapDataKey(Context context, String keyVersion, byte[] wrapped, byte[] wrappingAad) {
                return new byte[31]; // never usable as an AES-256 DEK
            }
        };
        ClassifiedPayloadProtection guarded = new ClassifiedPayloadProtection(invalid, APPROVED_FIXTURE, 128);
        assertDenied(() -> guarded.seal(CONTEXT, DATA));
        assertDenied(() -> guarded.open(CONTEXT, e));
    }

    @Test
    void hardAndConfiguredBoundsFailBeforeProviderCalls() {
        SyntheticKeys keys = new SyntheticKeys();
        ClassifiedPayloadProtection small = new ClassifiedPayloadProtection(keys, APPROVED_FIXTURE, 8);
        assertDenied(() -> small.seal(CONTEXT, null));
        assertDenied(() -> small.seal(CONTEXT, new byte[0]));
        assertDenied(() -> small.seal(CONTEXT, new byte[9]));
        assertEquals(0, keys.totalCalls());
        byte[] atLimit = new byte[8];
        assertArrayEquals(atLimit, small.open(CONTEXT, small.seal(CONTEXT, atLimit)));

        Envelope larger = enabled(keys).seal(CONTEXT, DATA);
        int calls = keys.totalCalls();
        assertDenied(() -> small.open(CONTEXT, larger));
        assertEquals(calls, keys.totalCalls());
        assertDenied(() -> new ClassifiedPayloadProtection(keys, APPROVED_FIXTURE, 0));
        assertDenied(() -> new ClassifiedPayloadProtection(keys, APPROVED_FIXTURE,
                HARD_MAX_PLAINTEXT_BYTES + 1));
        assertDenied(() -> new Envelope(1, "key-v1", new byte[4097], new byte[12], new byte[17]));
        assertDenied(() -> new Envelope(1, "key-v1", new byte[40], new byte[13], new byte[17]));
        assertDenied(() -> new Envelope(1, "key-v1", new byte[40], new byte[12],
                new byte[HARD_MAX_PLAINTEXT_BYTES + 17]));
        assertDenied(() -> context("org/A?secret=marker", ResourceKind.TASK_ATTEMPT, "task-9",
                7L, "payload-2", Classification.CLASSIFIED_WORKFLOW_DATA, Purpose.WORKFLOW_RECOVERY));
        assertDenied(() -> context("org-A", ResourceKind.TASK_ATTEMPT, "task-9",
                0L, "payload-2", Classification.CLASSIFIED_WORKFLOW_DATA, Purpose.WORKFLOW_RECOVERY));
    }

    private static Context context(String tenant, ResourceKind kind, String resource, long version,
                                   String payload, Classification classification, Purpose purpose) {
        return new Context(tenant, kind, resource, version, payload, classification, purpose);
    }

    private static ClassifiedPayloadProtection enabled(SyntheticKeys keys) {
        return new ClassifiedPayloadProtection(keys, APPROVED_FIXTURE, 1024);
    }

    private static byte[] flipped(byte[] original) {
        byte[] changed = original.clone();
        changed[0] ^= 1;
        return changed;
    }

    private static String encode(byte[] value) {
        return Base64.getEncoder().encodeToString(value);
    }

    private static void assertDenied(Runnable command) {
        ProtectionException failure = assertThrows(ProtectionException.class, command::run);
        assertEquals("Protected payload unavailable", failure.getMessage());
        assertNull(failure.getCause());
        assertFalse(failure.toString().contains("synthetic"));
    }

    /** Isolated test-only KEK provider; all keys are freshly generated, never configured. */
    private static final class SyntheticKeys implements ManagedKeyProvider {
        private final SecureRandom random = new SecureRandom();
        private final Map<String, byte[]> versions = new HashMap<>();
        private final Set<String> dataKeyFingerprints = new HashSet<>();
        private final boolean ignoreWrappingAad;
        private String active = "key-v1";
        private String lastUnwrapRequested;
        private Context lastWrapContext;
        private Context lastUnwrapContext;
        private byte[] lastSyntheticDek;
        private byte[] lastWrappingAad;
        private int currentCalls;
        private int wrapCalls;
        private int unwrapCalls;

        SyntheticKeys() { this(false); }

        SyntheticKeys(boolean ignoreWrappingAad) {
            this.ignoreWrappingAad = ignoreWrappingAad;
            addVersion(active);
        }

        private void addVersion(String version) {
            byte[] key = new byte[32];
            random.nextBytes(key);
            versions.put(version, key);
        }

        int totalCalls() {
            return currentCalls + wrapCalls + unwrapCalls;
        }

        @Override
        public String currentKeyVersion(Context context) {
            currentCalls++;
            return active;
        }

        @Override
        public byte[] wrapDataKey(Context context, String version, byte[] dataKey, byte[] aad) {
            wrapCalls++;
            lastWrapContext = context;
            try {
                // Synthetic DEKs only: held in the test fixture to exercise legitimate rewrap.
                if (lastSyntheticDek != null) Arrays.fill(lastSyntheticDek, (byte) 0);
                lastSyntheticDek = dataKey.clone();
                lastWrappingAad = aad.clone();
                dataKeyFingerprints.add(encode(MessageDigest.getInstance("SHA-256").digest(dataKey)));
                byte[] nonce = new byte[12];
                random.nextBytes(nonce);
                Cipher cipher = initialized(Cipher.ENCRYPT_MODE, version, nonce, aad);
                byte[] encrypted = cipher.doFinal(dataKey);
                byte[] combined = Arrays.copyOf(nonce, nonce.length + encrypted.length);
                System.arraycopy(encrypted, 0, combined, nonce.length, encrypted.length);
                return combined;
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("synthetic fixture unavailable", e);
            }
        }

        @Override
        public byte[] unwrapDataKey(Context context, String version, byte[] wrapped, byte[] aad)
                throws GeneralSecurityException {
            unwrapCalls++;
            lastUnwrapContext = context;
            lastUnwrapRequested = version;
            byte[] nonce = Arrays.copyOf(wrapped, 12);
            return initialized(Cipher.DECRYPT_MODE, version, nonce, aad)
                    .doFinal(Arrays.copyOfRange(wrapped, 12, wrapped.length));
        }

        private Cipher initialized(int mode, String version, byte[] nonce, byte[] aad)
                throws GeneralSecurityException {
            byte[] key = versions.get(version);
            if (key == null) throw new GeneralSecurityException("synthetic provider key missing");
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            if (!ignoreWrappingAad) cipher.updateAAD(aad);
            return cipher;
        }
    }
}
