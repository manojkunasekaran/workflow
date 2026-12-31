package com.app.persistence.admission;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;

/** Existing admission digest encoding shared with read-only usage projection. */
final class AdmissionHmac {
    private final byte[] key;

    AdmissionHmac(byte[] stableKey) {
        if (stableKey == null || stableKey.length < 32)
            throw new IllegalArgumentException("Stable admission HMAC key required");
        key = stableKey.clone();
    }

    String digest(String... parts) {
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
