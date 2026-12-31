package com.app.crypto.util;

import com.app.crypto.config.properties.CryptoProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class EncryptionService {

    private static final String ALGORITHM = "AES/GCM/NoPadding";
    private static final int TAG_LENGTH_BIT = 128;
    private static final int IV_LENGTH_BYTE = 12;
    private static final int TAG_LENGTH_BYTE = TAG_LENGTH_BIT / 8;
    // Above any single persisted BSON credential value; bound legacy runtime allocations.
    private static final int MAX_PLAINTEXT_BYTES = 16 * 1024 * 1024;
    private static final int MIN_ENVELOPE_BYTES = IV_LENGTH_BYTE + TAG_LENGTH_BYTE;
    private static final int MAX_ENVELOPE_BYTES = MAX_PLAINTEXT_BYTES + MIN_ENVELOPE_BYTES;
    private static final int MAX_ENCODED_CHARS = ((MAX_ENVELOPE_BYTES + 2) / 3) * 4;

    private final CryptoProperties cryptoProperties;
    private final SecureRandom secureRandom = new SecureRandom();

    public String encrypt(String rawValue) {
        if (rawValue == null || rawValue.isEmpty()) {
            return rawValue;
        }

        try {
            if (rawValue.length() > MAX_PLAINTEXT_BYTES) throw new IllegalArgumentException("Value too large");
            // Preserve the existing legacy charset contract for already stored credentials.
            byte[] plaintext = rawValue.getBytes();
            if (plaintext.length > MAX_PLAINTEXT_BYTES) throw new IllegalArgumentException("Value too large");
            byte[] iv = new byte[IV_LENGTH_BYTE];
            secureRandom.nextBytes(iv);

            Cipher cipher = Cipher.getInstance(ALGORITHM);
            GCMParameterSpec parameterSpec = new GCMParameterSpec(TAG_LENGTH_BIT, iv);
            SecretKeySpec keySpec = getSecretKeySpec();

            cipher.init(Cipher.ENCRYPT_MODE, keySpec, parameterSpec);
            byte[] encrypted = cipher.doFinal(plaintext);
            if (encrypted.length < TAG_LENGTH_BYTE || encrypted.length > MAX_PLAINTEXT_BYTES + TAG_LENGTH_BYTE)
                throw new IllegalArgumentException("Invalid encrypted length");
            int envelopeLength = Math.addExact(IV_LENGTH_BYTE, encrypted.length);
            if (envelopeLength > MAX_ENVELOPE_BYTES) throw new IllegalArgumentException("Value too large");
            ByteBuffer byteBuffer = ByteBuffer.allocate(envelopeLength);
            byteBuffer.put(iv);
            byteBuffer.put(encrypted);

            return Base64.getEncoder().encodeToString(byteBuffer.array());
        } catch (Exception e) {
            // Provider/key/ciphertext diagnostics must not leave the credential boundary.
            log.error("Failed to encrypt value");
            throw new RuntimeException("Encryption failed");
        }
    }

    public String decrypt(String encryptedValue) {
        if (encryptedValue == null || encryptedValue.isEmpty()) {
            return encryptedValue;
        }

        try {
            if (encryptedValue.length() > MAX_ENCODED_CHARS) throw new IllegalArgumentException("Value too large");
            byte[] decoded = Base64.getDecoder().decode(encryptedValue);
            if (decoded.length < MIN_ENVELOPE_BYTES || decoded.length > MAX_ENVELOPE_BYTES)
                throw new IllegalArgumentException("Invalid encrypted length");

            Cipher cipher = Cipher.getInstance(ALGORITHM);
            GCMParameterSpec parameterSpec = new GCMParameterSpec(TAG_LENGTH_BIT, decoded, 0, IV_LENGTH_BYTE);
            SecretKeySpec keySpec = getSecretKeySpec();

            cipher.init(Cipher.DECRYPT_MODE, keySpec, parameterSpec);
            // The envelope size check above proves a positive bounded ciphertext/tag length.
            byte[] decrypted = cipher.doFinal(decoded, IV_LENGTH_BYTE, decoded.length - IV_LENGTH_BYTE);

            return new String(decrypted);
        } catch (Exception e) {
            log.error("Failed to decrypt value");
            throw new RuntimeException("Decryption failed");
        }
    }

    public Map<String, String> encryptMap(Map<String, String> rawMap) {
        if (rawMap == null) return null;
        Map<String, String> encryptedMap = new HashMap<>();
        rawMap.forEach((k, v) -> encryptedMap.put(k, encrypt(v)));
        return encryptedMap;
    }

    public Map<String, String> decryptMap(Map<String, String> encryptedMap) {
        if (encryptedMap == null) return null;
        Map<String, String> decryptedMap = new HashMap<>();
        encryptedMap.forEach((k, v) -> decryptedMap.put(k, decrypt(v)));
        return decryptedMap;
    }

    private SecretKeySpec getSecretKeySpec() {
        String base64Key = cryptoProperties.getEncryptionKey();
        if (base64Key == null || base64Key.isBlank()) {
            throw new IllegalStateException("Encryption key is missing. Ensure workflow.crypto.encryption-key is set in application.properties or via ENCRYPTION_KEY environment variable.");
        }
        // A 32-byte key has 43 unpadded or 44 padded Base64 characters.
        if (base64Key.length() < 43 || base64Key.length() > 44)
            throw new IllegalStateException("Encryption key must be 32 bytes (256-bit) after base64 decoding.");
        byte[] keyBytes = Base64.getDecoder().decode(base64Key);
        if (keyBytes.length != 32) {
            throw new IllegalStateException("Encryption key must be 32 bytes (256-bit) after base64 decoding.");
        }
        return new SecretKeySpec(keyBytes, "AES");
    }
}
