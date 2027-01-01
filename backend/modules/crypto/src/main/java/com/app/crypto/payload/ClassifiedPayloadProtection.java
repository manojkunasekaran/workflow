package com.app.crypto.payload;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Dormant envelope contract for separately retained, explicitly approved workflow
 * data. This is NOT the legacy credential encryption format, an audit body
 * collector, an authentication mechanism, or an authorization adapter.
 *
 * The caller supplies an independently verified immutable context. Providers and
 * policies are deployment-approved trust boundaries, not user input.
 */
public final class ClassifiedPayloadProtection {

    private static final int FORMAT_V1 = 1;
    private static final int DEK_BYTES = 32;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BYTES = 16;
    private static final String ALGORITHM = "AES/GCM/NoPadding";
    private static final int MIN_WRAPPED_KEY_BYTES = DEK_BYTES + 8;
    private static final int MAX_WRAPPED_KEY_BYTES = 4 * 1024;
    public static final int HARD_MAX_PLAINTEXT_BYTES = 64 * 1024;
    public static final int DEFAULT_MAX_PLAINTEXT_BYTES = 16 * 1024;
    private static final Pattern OPAQUE_ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");

    public enum ResourceKind {
        ROOT_EXECUTION, TASK_ATTEMPT, REQUEST_DIAGNOSTIC
    }

    public enum Classification {
        CLASSIFIED_WORKFLOW_DATA, SANITIZED_DIAGNOSTIC, AUTHENTICATION_SECRET, UNCLASSIFIED
    }

    public enum Purpose {
        WORKFLOW_RECOVERY, SHORT_LIVED_DIAGNOSTIC
    }

    public enum Action {
        SEAL, OPEN
    }

    /**
     * Only opaque server-established identifiers, never names, user-supplied
     * tenant headers, URLs, or raw provider data. resourceVersion is immutable
     * (e.g. generation/version), not a mutable "latest" pointer.
     */
    public record Context(
            String tenantId,
            ResourceKind resourceKind,
            String resourceId,
            long resourceVersion,
            String payloadId,
            Classification classification,
            Purpose purpose) {

        public Context {
            requireId(tenantId);
            requireId(resourceId);
            requireId(payloadId);
            if (resourceVersion <= 0 || resourceKind == null || classification == null || purpose == null) {
                throw unavailable();
            }
        }

        @Override
        public String toString() {
            return "ProtectedPayloadContext[redacted]";
        }
    }

    /**
     * A real policy must independently authorize write and read for the exact
     * verified context, enforce approved field selection/purpose and retention,
     * and ensure durable access evidence before granting OPEN.
     */
    @FunctionalInterface
    public interface AccessPolicy {
        boolean permits(Action action, Context context);

        static AccessPolicy metadataOnly() {
            return (action, context) -> false;
        }
    }

    /**
     * Deployment-approved managed KEK integration. Implementations must use
     * authenticated wrapping (or KMS equivalent), bind the supplied canonical
     * wrapping AAD, and enforce tenant/purpose restrictions independently using
     * the same immutable typed context, not by parsing the AAD.
     *
     * Key IDs are opaque immutable versions, NOT rotating aliases. Unwrap
     * resolves exactly the specified version or fails; never try other keys.
     * Input arrays are borrowed, read-only, and must never be retained/logged.
     * Returned arrays are caller-owned; unwrap returns a fresh 32-byte DEK
     * which this service clears. No plaintext data key is persisted.
     *
     * No concrete managed provider or production keys are supplied here.
     */
    public interface ManagedKeyProvider {
        String currentKeyVersion(Context context) throws GeneralSecurityException;

        byte[] wrapDataKey(Context context, String keyVersion, byte[] dataKey, byte[] wrappingAad)
                throws GeneralSecurityException;

        byte[] unwrapDataKey(Context context, String keyVersion, byte[] wrappedDataKey, byte[] wrappingAad)
                throws GeneralSecurityException;
    }

    /**
     * Immutable, bounded storage contract. Fields are ciphertext-only; the
     * independently established Context is supplied at open time. Persistence
     * adapters must also bound the serialized transport before deserializing
     * these byte arrays. Unsupported positive formats never enter the V1 reader.
     */
    public static final class Envelope {
        private final int formatVersion;
        private final String keyVersion;
        private final byte[] wrappedDataKey;
        private final byte[] nonce;
        private final byte[] ciphertext;

        public Envelope(int formatVersion, String keyVersion, byte[] wrappedDataKey,
                        byte[] nonce, byte[] ciphertext) {
            requireId(keyVersion);
            if (formatVersion <= 0
                    || !within(wrappedDataKey, MIN_WRAPPED_KEY_BYTES, MAX_WRAPPED_KEY_BYTES)
                    || !within(nonce, NONCE_BYTES, NONCE_BYTES)
                    || !within(ciphertext, TAG_BYTES + 1, HARD_MAX_PLAINTEXT_BYTES + TAG_BYTES)) {
                throw unavailable();
            }
            this.formatVersion = formatVersion;
            this.keyVersion = keyVersion;
            this.wrappedDataKey = wrappedDataKey.clone();
            this.nonce = nonce.clone();
            this.ciphertext = ciphertext.clone();
        }

        public int formatVersion() { return formatVersion; }
        public String keyVersion() { return keyVersion; }
        public byte[] wrappedDataKey() { return wrappedDataKey.clone(); }
        public byte[] nonce() { return nonce.clone(); }
        public byte[] ciphertext() { return ciphertext.clone(); }

        @Override
        public String toString() {
            return "ProtectedPayloadEnvelope[redacted]";
        }
    }

    /** Fixed generic failure; do not chain provider, parser, or cipher messages. */
    public static final class ProtectionException extends RuntimeException {
        private ProtectionException() {
            super("Protected payload unavailable");
        }
    }

    private final ManagedKeyProvider keys;
    private final AccessPolicy policy;
    private final int maxPlaintextBytes;
    private final SecureRandom random = new SecureRandom();

    /** Safe constructor: all payload capture and reveal remain disabled. */
    public ClassifiedPayloadProtection(ManagedKeyProvider keys) {
        this(keys, AccessPolicy.metadataOnly(), DEFAULT_MAX_PLAINTEXT_BYTES);
    }

    public ClassifiedPayloadProtection(ManagedKeyProvider keys, AccessPolicy policy, int maxPlaintextBytes) {
        this.keys = Objects.requireNonNull(keys);
        this.policy = Objects.requireNonNull(policy);
        if (maxPlaintextBytes < 1 || maxPlaintextBytes > HARD_MAX_PLAINTEXT_BYTES) {
            throw unavailable();
        }
        this.maxPlaintextBytes = maxPlaintextBytes;
    }

    /**
     * Seal approved nonempty data. Metadata-only processing should not pass a
     * payload into this method at all. Denied or unavailable protection never
     * returns a successful plaintext fallback.
     */
    public Envelope seal(Context context, byte[] approvedPlaintext) {
        return seal(context, approvedPlaintext, null);
    }

    /** Check only the concrete mounted provider lifecycle, never any payload or caller authorization. */
    public boolean hasOpenMountedNativeProvider() {
        return keys instanceof MountedPayloadKeyRing mounted && mounted.isOpen();
    }

    /**
     * Inventory-only preflight for the closed native result protocol. The final
     * mounted implementation is local, bounded and read-only; never call an
     * arbitrary policy or managed-provider callback from a replayable database
     * transaction. This is NOT a data access grant or a promise that later
     * cryptographic operations will succeed.
     */
    public MountedPayloadKeyRing.NativeKeyIdentity currentMountedNativeSealIdentity(Context context) {
        if (!(keys instanceof MountedPayloadKeyRing mounted)) throw unavailable();
        try {
            var identity = mounted.currentNativeKeyIdentity(context);
            requireId(identity.version());
            if (identity.contextProof() == null || !identity.contextProof().matches("[0-9a-f]{64}")) throw unavailable();
            return identity;
        } catch (Exception ignored) {
            throw unavailable();
        }
    }

    /**
     * Seal only under the exact current mounted key version committed by the
     * native claim. Independently enforce the usual SEAL access policy and
     * never switch to another active key if the claimed version is stale.
     */
    public Envelope sealMountedNative(Context context, byte[] approvedPlaintext, String claimedKeyVersion) {
        requireId(claimedKeyVersion);
        if (!(keys instanceof MountedPayloadKeyRing)) throw unavailable();
        return seal(context, approvedPlaintext, claimedKeyVersion);
    }

    private Envelope seal(Context context, byte[] approvedPlaintext, String expectedKeyVersion) {
        byte[] dataKey = null;
        byte[] plaintextCopy = null;
        byte[] providerKey = null;
        byte[] wrappedDataKey = null;
        try {
            authorize(Action.SEAL, context);
            if (!within(approvedPlaintext, 1, maxPlaintextBytes)) {
                throw unavailable();
            }
            plaintextCopy = approvedPlaintext.clone();
            String keyVersion = keys.currentKeyVersion(context);
            requireId(keyVersion);
            if (expectedKeyVersion != null && !expectedKeyVersion.equals(keyVersion)) throw unavailable();

            dataKey = new byte[DEK_BYTES];
            random.nextBytes(dataKey);
            byte[] nonce = new byte[NONCE_BYTES];
            random.nextBytes(nonce);
            providerKey = dataKey.clone();
            wrappedDataKey = keys.wrapDataKey(context, keyVersion, providerKey,
                    aad("workflow-payload-wrap-v1", context, keyVersion, null));
            if (!within(wrappedDataKey, MIN_WRAPPED_KEY_BYTES, MAX_WRAPPED_KEY_BYTES)) {
                throw unavailable();
            }
            byte[] wrappedCopy = wrappedDataKey.clone();

            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(dataKey, "AES"),
                    new GCMParameterSpec(TAG_BYTES * 8, nonce));
            cipher.updateAAD(aad("workflow-payload-data-v1", context, keyVersion, wrappedCopy));
            byte[] ciphertext = cipher.doFinal(plaintextCopy);
            return new Envelope(FORMAT_V1, keyVersion, wrappedCopy, nonce, ciphertext);
        } catch (Exception ignored) {
            throw unavailable();
        } finally {
            clear(wrappedDataKey);
            clear(providerKey);
            clear(dataKey);
            clear(plaintextCopy);
        }
    }

    /**
     * Open only under independently verified expected context and read policy.
     * Caller owns returned plaintext bytes and must bound their lifetime and
     * clear them after use. No in-memory Java zeroization guarantee is implied.
     */
    public byte[] open(Context expectedContext, Envelope envelope) {
        byte[] dataKey = null;
        byte[] plaintext = null;
        try {
            authorize(Action.OPEN, expectedContext);
            if (envelope == null || envelope.formatVersion != FORMAT_V1
                    || !within(envelope.ciphertext, TAG_BYTES + 1, maxPlaintextBytes + TAG_BYTES)) {
                throw unavailable();
            }
            dataKey = keys.unwrapDataKey(expectedContext, envelope.keyVersion, envelope.wrappedDataKey(),
                    aad("workflow-payload-wrap-v1", expectedContext, envelope.keyVersion, null));
            if (!within(dataKey, DEK_BYTES, DEK_BYTES)) {
                throw unavailable();
            }

            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(dataKey, "AES"),
                    new GCMParameterSpec(TAG_BYTES * 8, envelope.nonce));
            cipher.updateAAD(aad("workflow-payload-data-v1", expectedContext,
                    envelope.keyVersion, envelope.wrappedDataKey));
            plaintext = cipher.doFinal(envelope.ciphertext);
            if (!within(plaintext, 1, maxPlaintextBytes)) {
                throw unavailable();
            }
            byte[] result = plaintext;
            plaintext = null; // transfer ownership only after AEAD authentication
            return result;
        } catch (Exception ignored) {
            throw unavailable();
        } finally {
            clear(dataKey);
            clear(plaintext);
        }
    }

    private void authorize(Action action, Context context) {
        // Hard denial is independent of a deployment policy configuration.
        boolean recovery = context != null && context.purpose() == Purpose.WORKFLOW_RECOVERY
                && context.classification() == Classification.CLASSIFIED_WORKFLOW_DATA
                && context.resourceKind() != ResourceKind.REQUEST_DIAGNOSTIC;
        boolean diagnostic = context != null && context.purpose() == Purpose.SHORT_LIVED_DIAGNOSTIC
                && context.classification() == Classification.SANITIZED_DIAGNOSTIC;
        if (!(recovery || diagnostic) || !policy.permits(action, context)) {
            throw unavailable();
        }
    }

    /**
     * Versioned, domain-separated canonical binary encoding, not delimiter-
     * concatenation or mutable JSON. Each string is UTF-8 with a 32-bit length.
     * The content AEAD additionally binds the exact wrapped DEK bytes.
     */
    private static byte[] aad(String domain, Context context, String keyVersion, byte[] wrapped)
            throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            write(out, domain);
            out.writeInt(FORMAT_V1);
            write(out, ALGORITHM);
            write(out, context.tenantId());
            write(out, context.resourceKind().name());
            write(out, context.resourceId());
            out.writeLong(context.resourceVersion());
            write(out, context.payloadId());
            write(out, context.classification().name());
            write(out, context.purpose().name());
            write(out, keyVersion);
            if (wrapped != null) {
                out.writeInt(wrapped.length);
                out.write(wrapped);
            }
        }
        return bytes.toByteArray();
    }

    private static void write(DataOutputStream out, String value) throws IOException {
        byte[] encoded = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(encoded.length);
        out.write(encoded);
    }

    private static void requireId(String id) {
        if (id == null || !OPAQUE_ID.matcher(id).matches()) {
            throw unavailable();
        }
    }

    private static boolean within(byte[] array, int min, int max) {
        return array != null && array.length >= min && array.length <= max;
    }

    private static void clear(byte[] array) {
        if (array != null) Arrays.fill(array, (byte) 0);
    }

    private static ProtectionException unavailable() {
        return new ProtectionException();
    }
}
