package com.app.crypto.payload;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.regex.Pattern;

/**
 * Operator-managed stable admission HMAC material. This is intentionally
 * independent of rotating payload KEKs: admission, quota and evidence IDs are
 * historical identity, so substituting a version would change their meaning.
 * No generation, fallback, key export, automatic rotation or identity repair.
 */
public final class MountedAdmissionHmacKey implements AutoCloseable {
    private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final int MAX_PARTS = 2048;
    private static final int MAX_PART_CHARS = 65_536;
    private static final long MAX_TOTAL_BYTES = 2L * 1024 * 1024;
    private final byte[] key;
    private final String version;
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock(true);
    private boolean closed;

    private MountedAdmissionHmacKey(String version, byte[] key) {
        this.version = version;
        this.key = key;
    }

    public static MountedAdmissionHmacKey load(String version, Path privateFile) throws GeneralSecurityException {
        if (version == null || !VERSION.matcher(version).matches()) throw unavailable();
        try {
            // The same private POSIX regular-file boundary, not the same KEK.
            return new MountedAdmissionHmacKey(version, MountedPayloadKeyRing.readPrivateKey(privateFile));
        } catch (Exception rejected) {
            throw unavailable();
        }
    }

    /** Exact existing admission digest encoding: length-framed UTF-8 parts. */
    public String digest(String... parts) {
        var read = lifecycle.readLock();
        read.lock();
        byte[] output = null;
        try {
            if (closed || parts == null || parts.length < 1 || parts.length > MAX_PARTS) throw unavailable();
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            long total = 0;
            for (String part : parts) {
                if (part == null || part.length() > MAX_PART_CHARS) throw unavailable();
                byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
                try {
                    total += Integer.BYTES + (long) bytes.length;
                    if (total > MAX_TOTAL_BYTES) throw unavailable();
                    mac.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
                    mac.update(bytes);
                } finally {
                    Arrays.fill(bytes, (byte) 0);
                }
            }
            output = mac.doFinal();
            return HexFormat.of().formatHex(output);
        } catch (Exception rejected) {
            throw new IllegalStateException("Managed admission HMAC unavailable");
        } finally {
            if (output != null) Arrays.fill(output, (byte) 0);
            read.unlock();
        }
    }

    public record Identity(String version, String binding) {
        @Override public String toString() { return "MountedAdmissionHmacIdentity[redacted]"; }
    }

    /** Operator preparation binding; never an authorization or READY grant. */
    public Identity identity() {
        return new Identity(version, digest("mounted-admission-hmac-identity-v1", version));
    }

    public boolean isOpen() {
        var read = lifecycle.readLock();
        read.lock();
        try { return !closed; }
        finally { read.unlock(); }
    }

    /** Internal cross-inventory reuse detection, without exporting either key. */
    boolean matchesMaterial(byte[] other) {
        var read = lifecycle.readLock();
        read.lock();
        try {
            if (closed || other == null) throw new IllegalStateException("Managed admission HMAC unavailable");
            return MessageDigest.isEqual(key, other);
        } finally {
            read.unlock();
        }
    }

    @Override public void close() {
        var write = lifecycle.writeLock();
        write.lock();
        try {
            if (!closed) {
                closed = true;
                Arrays.fill(key, (byte) 0);
            }
        } finally {
            write.unlock();
        }
    }

    @Override public String toString() { return "MountedAdmissionHmacKey[redacted]"; }

    private static GeneralSecurityException unavailable() {
        return new GeneralSecurityException("Managed admission HMAC unavailable");
    }
}
