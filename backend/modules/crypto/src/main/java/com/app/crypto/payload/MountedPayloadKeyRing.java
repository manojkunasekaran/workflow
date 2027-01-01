package com.app.crypto.payload;

import com.app.crypto.payload.ClassifiedPayloadProtection.Context;
import com.app.crypto.payload.ClassifiedPayloadProtection.Classification;
import com.app.crypto.payload.ClassifiedPayloadProtection.Purpose;
import com.app.crypto.payload.ClassifiedPayloadProtection.ResourceKind;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.regex.Pattern;

/**
 * Operator-managed, immutable, per-tenant versioned KEKs loaded from private
 * regular files. This is a local mounted-secret provider, not a remote KMS,
 * access grant, or authorization/retention policy. No keys are generated on
 * startup, derived from tenant identifiers, or obtained from credential crypto.
 *
 * The only supported scope today is the native deterministic task-result
 * recovery contract. The caller must still enforce independently audited
 * ClassifiedPayloadProtection policies before seal/open.
 */
public final class MountedPayloadKeyRing implements ClassifiedPayloadProtection.ManagedKeyProvider, AutoCloseable {

    private static final int KEY_BYTES = 32;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BYTES = 16;
    private static final int WRAP_FORMAT = 1;
    private static final int WRAPPED_BYTES = 1 + NONCE_BYTES + KEY_BYTES + TAG_BYTES;
    private static final int MAX_AAD_BYTES = 4096;
    private static final int MAX_TENANTS = 256;
    private static final int MAX_VERSIONS = 8;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final byte[] HKDF_SALT =
            "wap-mounted-native-kek-hkdf-salt-v1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] HKDF_INFO =
            "wap-mounted-native-kek-wrap-v1".getBytes(StandardCharsets.US_ASCII);

    public record VersionFile(String version, Path file) {
        @Override public String toString() { return "PayloadKeyVersionFile[redacted]"; }
    }

    public record TenantFiles(String tenantId, String activeVersion, List<VersionFile> versions) {
        @Override public String toString() { return "PayloadTenantKeyFiles[redacted]"; }
    }

    private record TenantKeys(String activeVersion, Map<String, byte[]> versions) {}

    private final Map<String, TenantKeys> tenants;
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private final SecureRandom random = new SecureRandom();
    private boolean closed;

    private MountedPayloadKeyRing(Map<String, TenantKeys> tenants) {
        this.tenants = Map.copyOf(tenants);
    }

    /**
     * Load a bounded, exact inventory once. Removed versions never fall back to
     * the active key. Rotate by provisioning a new immutable inventory and
     * restarting the process; never replace bytes under an existing identity.
     */
    public static MountedPayloadKeyRing load(List<TenantFiles> inventory) throws GeneralSecurityException {
        Map<String, TenantKeys> tenants = new HashMap<>();
        List<byte[]> ownedKeys = new ArrayList<>();
        Set<ByteBuffer> seenFingerprints = new HashSet<>();
        boolean returned = false;
        try {
            if (inventory == null || inventory.isEmpty() || inventory.size() > MAX_TENANTS) throw unavailable();
            for (TenantFiles tenant : inventory) {
                if (tenant == null || !validId(tenant.tenantId()) || !validId(tenant.activeVersion())
                        || tenants.containsKey(tenant.tenantId()) || tenant.versions() == null
                        || tenant.versions().isEmpty() || tenant.versions().size() > MAX_VERSIONS) {
                    throw unavailable();
                }
                Map<String, byte[]> versions = new HashMap<>();
                for (VersionFile entry : tenant.versions()) {
                    if (entry == null || !validId(entry.version()) || versions.containsKey(entry.version())) {
                        throw unavailable();
                    }
                    byte[] key = readPrivateKey(entry.file());
                    ownedKeys.add(key);
                    // Do not silently alias identical KEKs under different tenants or versions.
                    byte[] fingerprint = MessageDigest.getInstance("SHA-256").digest(key);
                    if (!seenFingerprints.add(ByteBuffer.wrap(fingerprint))) {
                        clear(fingerprint);
                        throw unavailable();
                    }
                    versions.put(entry.version(), key);
                }
                if (!versions.containsKey(tenant.activeVersion())) throw unavailable();
                tenants.put(tenant.tenantId(), new TenantKeys(tenant.activeVersion(), Map.copyOf(versions)));
            }
            var provider = new MountedPayloadKeyRing(tenants);
            returned = true;
            return provider;
        } catch (Exception failure) {
            // No file path, identifier, raw key bytes, or provider cause in the error.
            throw unavailable();
        } finally {
            for (ByteBuffer fingerprint : seenFingerprints) clear(fingerprint.array());
            if (!returned) ownedKeys.forEach(MountedPayloadKeyRing::clear);
        }
    }

    static byte[] readPrivateKey(Path file) throws IOException, GeneralSecurityException {
        if (file == null || !file.isAbsolute() || !file.equals(file.normalize())
                || !file.equals(file.toRealPath())) throw unavailable();
        var before = Files.readAttributes(file, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!validKeyFile(before)) throw unavailable();
        byte[] buffer = new byte[KEY_BYTES + 1];
        try {
            try (SeekableByteChannel channel = Files.newByteChannel(file,
                    Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
                if (channel.size() != KEY_BYTES) throw unavailable();
                ByteBuffer bytes = ByteBuffer.wrap(buffer);
                while (bytes.hasRemaining()) {
                    int read = channel.read(bytes);
                    if (read == -1) break;
                    if (read == 0) throw unavailable();
                }
                if (bytes.position() != KEY_BYTES) throw unavailable();
            }
            var after = Files.readAttributes(file, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!validKeyFile(after) || !Objects.equals(before.fileKey(), after.fileKey())
                    || !before.lastModifiedTime().equals(after.lastModifiedTime())
                    || !before.owner().equals(after.owner()) || !before.group().equals(after.group())
                    || !before.permissions().equals(after.permissions())) throw unavailable();
            byte[] key = Arrays.copyOf(buffer, KEY_BYTES);
            // All-zero placeholders are never valid deployment secrets.
            boolean nonzero = false;
            for (byte value : key) nonzero |= value != 0;
            if (!nonzero) {
                clear(key);
                throw unavailable();
            }
            return key;
        } finally {
            clear(buffer);
        }
    }

    private static boolean validKeyFile(PosixFileAttributes attributes) {
        var permissions = attributes.permissions();
        return attributes.isRegularFile() && attributes.fileKey() != null && attributes.size() == KEY_BYTES
                && (permissions.equals(PosixFilePermissions.fromString("r--------"))
                || permissions.equals(PosixFilePermissions.fromString("r--r-----"))
                || permissions.equals(PosixFilePermissions.fromString("rw-------"))
                || permissions.equals(PosixFilePermissions.fromString("rw-r-----")));
    }

    /**
     * Ensure admission HMAC and all managed payload KEKs are distinct,
     * including retired versions. This check never exports key material.
     */
    public boolean sharesMaterialWith(MountedAdmissionHmacKey admissionKey) {
        var read = lifecycle.readLock();
        read.lock();
        try {
            if (closed || admissionKey == null || !admissionKey.isOpen())
                throw new IllegalStateException("Managed native payload key unavailable");
            return tenants.values().stream().flatMap(tenant -> tenant.versions().values().stream())
                    .anyMatch(admissionKey::matchesMaterial);
        } finally {
            read.unlock();
        }
    }

    /** Lifecycle readiness only; exact tenant/context key selection is still required. */
    public boolean isOpen() {
        var read = lifecycle.readLock();
        read.lock();
        try { return !closed; }
        finally { read.unlock(); }
    }

    @Override
    public String currentKeyVersion(Context context) throws GeneralSecurityException {
        var read = lifecycle.readLock();
        read.lock();
        try { return tenant(context).activeVersion(); }
        finally { read.unlock(); }
    }

    /**
     * Context-specific key identity proof for native claim fencing. This is a
     * local read-only operation, not a key export, payload seal/open, or access
     * grant. Callers must never log/persist this proof directly; the admission
     * store binds it under its separate HMAC to the exact immutable claim.
     */
    public record NativeKeyIdentity(String version, String contextProof) {
        @Override public String toString() { return "NativeKeyIdentity[redacted]"; }
    }

    public NativeKeyIdentity currentNativeKeyIdentity(Context context) throws GeneralSecurityException {
        var read = lifecycle.readLock();
        read.lock();
        byte[] prk = null;
        byte[] proof = null;
        try {
            TenantKeys tenant = tenant(context);
            String version = tenant.activeVersion();
            // HKDF extract + distinct one-block expand (never reuse the wrapping key).
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(HKDF_SALT, "HmacSHA256"));
            prk = mac.doFinal(tenant.versions().get(version));
            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            part(mac, "wap-mounted-native-key-identity-v1".getBytes(StandardCharsets.US_ASCII));
            scopeParts(mac, context, version);
            mac.update((byte) 1);
            proof = mac.doFinal();
            return new NativeKeyIdentity(version, java.util.HexFormat.of().formatHex(proof));
        } catch (Exception failure) {
            throw unavailable();
        } finally {
            clear(proof);
            clear(prk);
            read.unlock();
        }
    }

    @Override
    public byte[] wrapDataKey(Context context, String keyVersion, byte[] dataKey, byte[] wrappingAad)
            throws GeneralSecurityException {
        var read = lifecycle.readLock();
        read.lock();
        byte[] derived = null;
        try {
            TenantKeys tenant = tenant(context);
            if (!tenant.activeVersion().equals(keyVersion) || dataKey == null || dataKey.length != KEY_BYTES
                    || !validAad(wrappingAad)) throw unavailable();
            derived = derive(tenant.versions().get(keyVersion), context, keyVersion, wrappingAad);
            byte[] nonce = new byte[NONCE_BYTES];
            random.nextBytes(nonce);
            Cipher cipher = cipher(Cipher.ENCRYPT_MODE, derived, nonce, wrappingAad);
            byte[] encrypted = cipher.doFinal(dataKey);
            if (encrypted.length != KEY_BYTES + TAG_BYTES) throw unavailable();
            return ByteBuffer.allocate(WRAPPED_BYTES).put((byte) WRAP_FORMAT).put(nonce).put(encrypted).array();
        } catch (Exception failure) {
            throw unavailable();
        } finally {
            clear(derived);
            read.unlock();
        }
    }

    @Override
    public byte[] unwrapDataKey(Context context, String keyVersion, byte[] wrappedDataKey, byte[] wrappingAad)
            throws GeneralSecurityException {
        var read = lifecycle.readLock();
        read.lock();
        byte[] derived = null;
        byte[] plaintext = null;
        try {
            TenantKeys tenant = tenant(context);
            if (!validId(keyVersion) || wrappedDataKey == null || wrappedDataKey.length != WRAPPED_BYTES
                    || wrappedDataKey[0] != WRAP_FORMAT || !validAad(wrappingAad)) throw unavailable();
            byte[] exact = tenant.versions().get(keyVersion);
            if (exact == null) throw unavailable();
            derived = derive(exact, context, keyVersion, wrappingAad);
            byte[] nonce = Arrays.copyOfRange(wrappedDataKey, 1, 1 + NONCE_BYTES);
            Cipher cipher = cipher(Cipher.DECRYPT_MODE, derived, nonce, wrappingAad);
            plaintext = cipher.doFinal(wrappedDataKey, 1 + NONCE_BYTES, KEY_BYTES + TAG_BYTES);
            if (plaintext.length != KEY_BYTES) throw unavailable();
            byte[] result = plaintext;
            plaintext = null;
            return result;
        } catch (Exception failure) {
            throw unavailable();
        } finally {
            clear(derived);
            clear(plaintext);
            read.unlock();
        }
    }

    private TenantKeys tenant(Context context) throws GeneralSecurityException {
        if (closed || context == null || context.resourceKind() != ResourceKind.TASK_ATTEMPT
                || context.classification() != Classification.CLASSIFIED_WORKFLOW_DATA
                || context.purpose() != Purpose.WORKFLOW_RECOVERY
                || !"native-sha256-result-v1".equals(context.payloadId())) throw unavailable();
        TenantKeys keys = tenants.get(context.tenantId());
        if (keys == null) throw unavailable();
        return keys;
    }

    /**
     * RFC 5869 HKDF-SHA-256: fixed public provider-domain salt, one expand
     * block for 32 bytes. Length-prefixed, typed immutable scope and exact
     * caller AAD make each resource/version a separate wrapping-key context.
     * AES-GCM also authenticates the supplied AAD directly. No AAD parsing.
     */
    private static byte[] derive(byte[] root, Context context, String version, byte[] aad)
            throws GeneralSecurityException {
        byte[] prk = null;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(HKDF_SALT, "HmacSHA256"));
            prk = mac.doFinal(root);
            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            part(mac, HKDF_INFO);
            scopeParts(mac, context, version);
            part(mac, aad);
            mac.update((byte) 1);
            return mac.doFinal();
        } finally {
            clear(prk);
        }
    }

    private static void scopeParts(Mac mac, Context context, String version) {
        part(mac, context.tenantId().getBytes(StandardCharsets.US_ASCII));
        part(mac, context.resourceKind().name().getBytes(StandardCharsets.US_ASCII));
        part(mac, context.resourceId().getBytes(StandardCharsets.US_ASCII));
        part(mac, ByteBuffer.allocate(Long.BYTES).putLong(context.resourceVersion()).array());
        part(mac, context.payloadId().getBytes(StandardCharsets.US_ASCII));
        part(mac, context.classification().name().getBytes(StandardCharsets.US_ASCII));
        part(mac, context.purpose().name().getBytes(StandardCharsets.US_ASCII));
        part(mac, version.getBytes(StandardCharsets.US_ASCII));
    }

    private static void part(Mac mac, byte[] value) {
        mac.update(ByteBuffer.allocate(Integer.BYTES).putInt(value.length).array());
        mac.update(value);
    }

    private static Cipher cipher(int mode, byte[] derived, byte[] nonce, byte[] aad)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(derived, "AES"), new GCMParameterSpec(TAG_BYTES * 8, nonce));
        cipher.updateAAD(aad);
        return cipher;
    }

    private static boolean validId(String id) { return id != null && ID.matcher(id).matches(); }
    private static boolean validAad(byte[] aad) { return aad != null && aad.length > 0 && aad.length <= MAX_AAD_BYTES; }
    private static void clear(byte[] value) { if (value != null) Arrays.fill(value, (byte) 0); }
    private static GeneralSecurityException unavailable() {
        return new GeneralSecurityException("Managed native payload key unavailable");
    }

    /** Stop new access and best-effort erase owned KEKs after current operations finish. */
    @Override
    public void close() {
        var write = lifecycle.writeLock();
        write.lock();
        try {
            if (!closed) {
                closed = true;
                tenants.values().forEach(tenant -> tenant.versions().values().forEach(MountedPayloadKeyRing::clear));
            }
        } finally {
            write.unlock();
        }
    }

    @Override public String toString() { return "MountedPayloadKeyRing[redacted]"; }
}
