package com.app.persistence.admission;

import com.app.crypto.payload.MountedAdmissionHmacKey;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;

/** Existing admission digest encoding shared with read-only usage projection. */
final class AdmissionHmac {
    private final byte[] key;
    private final MountedAdmissionHmacKey managed;

    /** Existing isolated/test composition; not a managed runtime identity. */
    AdmissionHmac(byte[] stableKey) {
        if (stableKey == null || stableKey.length < 32)
            throw new IllegalArgumentException("Stable admission HMAC key required");
        key = stableKey.clone();
        managed = null;
    }

    /** Borrow one operator-managed process lifecycle across all native stores. */
    static AdmissionHmac managed(MountedAdmissionHmacKey managed) {
        return new AdmissionHmac(managed);
    }

    private AdmissionHmac(MountedAdmissionHmacKey managed) {
        this.managed = Objects.requireNonNull(managed);
        if (!managed.isOpen()) throw new IllegalArgumentException("Managed admission HMAC required");
        key = null;
    }

    boolean usesManagedProvider() { return managed != null; }

    Optional<MountedAdmissionHmacKey.Identity> managedIdentity() {
        return managed != null && managed.isOpen() ? Optional.of(managed.identity()) : Optional.empty();
    }

    boolean distinctFromPayloadKeys(com.app.crypto.payload.MountedPayloadKeyRing ring) {
        return managed != null && managed.isOpen() && ring != null && ring.isOpen() && !ring.sharesMaterialWith(managed);
    }

    String digest(String... parts) {
        if (managed != null) return managed.digest(parts);
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            for (String part : parts) {
                byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
                mac.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                mac.update(bytes);
            }
            return HexFormat.of().formatHex(mac.doFinal());
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("Admission digest unavailable");
        }
    }
}
