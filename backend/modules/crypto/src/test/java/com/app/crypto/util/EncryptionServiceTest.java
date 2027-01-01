package com.app.crypto.util;

import com.app.crypto.config.properties.CryptoProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EncryptionServiceTest {

    private EncryptionService encryptionService;

    @BeforeEach
    void setUp() {
        CryptoProperties properties = new CryptoProperties();
        // Generate a random 32-byte key dynamically for testing
        byte[] keyBytes = new byte[32];
        new java.security.SecureRandom().nextBytes(keyBytes);
        properties.setEncryptionKey(java.util.Base64.getEncoder().encodeToString(keyBytes));
        encryptionService = new EncryptionService(properties);
    }

    @Test
    void testEncryptDecrypt() {
        String plainText = "MySuperSecretPassword123!";
        String encrypted = encryptionService.encrypt(plainText);
        
        assertThat(encrypted).isNotEqualTo(plainText);
        assertThat(encrypted).isNotBlank();
        
        String decrypted = encryptionService.decrypt(encrypted);
        assertThat(decrypted).isEqualTo(plainText);
    }

    @Test
    void testEncryptDecryptMap() {
        Map<String, String> rawMap = Map.of(
            "password", "secret",
            "token", "bearer_abc123"
        );
        
        Map<String, String> encryptedMap = encryptionService.encryptMap(rawMap);
        assertThat(encryptedMap).isNotNull();
        assertThat(encryptedMap.get("password")).isNotEqualTo("secret");
        
        Map<String, String> decryptedMap = encryptionService.decryptMap(encryptedMap);
        assertThat(decryptedMap).isEqualTo(rawMap);
    }

    @Test
    void legacyEnvelopeRemainsReadableAndTamperingFailsWithoutDiagnosticCause() throws Exception {
        String value = "credential-legacy-plain";
        byte[] testKey = new byte[32];
        byte[] legacyIv = new byte[12]; // deterministic isolated test vector only
        var properties = new CryptoProperties();
        properties.setEncryptionKey(java.util.Base64.getEncoder().encodeToString(testKey));
        var reader = new EncryptionService(properties);
        var legacyCipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        legacyCipher.init(javax.crypto.Cipher.ENCRYPT_MODE, new javax.crypto.spec.SecretKeySpec(testKey,"AES"),
                new javax.crypto.spec.GCMParameterSpec(128,legacyIv));
        byte[] ciphertext = legacyCipher.doFinal(value.getBytes());
        byte[] envelope = java.nio.ByteBuffer.allocate(legacyIv.length + ciphertext.length)
                .put(legacyIv).put(ciphertext).array();
        assertThat(envelope).hasSize(12 + value.getBytes().length + 16);
        assertThat(reader.decrypt(java.util.Base64.getEncoder().encodeToString(envelope))).isEqualTo(value);
        assertThatThrownBy(() -> encryptionService.decrypt(java.util.Base64.getEncoder().encodeToString(envelope)))
                .hasMessage("Decryption failed").hasNoCause();
        envelope[envelope.length - 1] ^= 1;
        assertThatThrownBy(() -> reader.decrypt(java.util.Base64.getEncoder().encodeToString(envelope)))
                .hasMessage("Decryption failed").hasNoCause();
    }

    @Test
    void malformedAndTruncatedEnvelopesAreRejectedWithoutExposingInput() {
        for (int size : new int[]{0, 1, 11, 12, 27}) {
            if (size == 0) continue; // empty stored value has existing pass-through semantics
            String encoded = java.util.Base64.getEncoder().encodeToString(new byte[size]);
            assertThatThrownBy(() -> encryptionService.decrypt(encoded))
                    .hasMessage("Decryption failed").hasNoCause();
        }
        assertThatThrownBy(() -> encryptionService.decrypt("secret-untrusted-invalid:base64"))
                .hasMessage("Decryption failed").hasNoCause();
    }

    @Test
    void oversizedInputRejectedBeforeCryptography() {
        assertThatThrownBy(() -> encryptionService.encrypt("a".repeat(16 * 1024 * 1024 + 1)))
                .hasMessage("Encryption failed").hasNoCause();
        int maximumEncoded = ((16 * 1024 * 1024 + 12 + 16 + 2) / 3) * 4;
        assertThatThrownBy(() -> encryptionService.decrypt("A".repeat(maximumEncoded + 1)))
                .hasMessage("Decryption failed").hasNoCause();
    }

    @Test
    void nullAndEmptyValueContractsRemainUnchanged() {
        assertThat(encryptionService.encrypt(null)).isNull();
        assertThat(encryptionService.decrypt(null)).isNull();
        assertThat(encryptionService.encrypt("")).isEmpty();
        assertThat(encryptionService.decrypt("")).isEmpty();
    }

    @Test
    void testInvalidKeyLengthThrowsException() {
        CryptoProperties invalidProps = new CryptoProperties();
        invalidProps.setEncryptionKey("shortkey");
        EncryptionService invalidService = new EncryptionService(invalidProps);
        
        assertThatThrownBy(() -> invalidService.encrypt("test"))
            .isInstanceOf(RuntimeException.class)
            .hasMessage("Encryption failed").hasNoCause();
    }
}
