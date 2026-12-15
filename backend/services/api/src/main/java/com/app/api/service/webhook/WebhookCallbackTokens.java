package com.app.api.service.webhook;

import com.app.api.config.properties.WorkflowApiProperties;
import com.app.common.entity.TriggerRegistration;
import com.app.common.util.DataTransformUtils;
import com.app.crypto.util.EncryptionService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;

/**
 * Issues, hashes and reveals the unguessable callback token that addresses a webhook.
 *
 * <p>The token is random (SecureRandom, at least 128 bits), stored only as a SHA-256 hash used for
 * lookup, and stored encrypted (AES-GCM via {@link EncryptionService}) so the URL can be shown in
 * the studio and registered with vendors.
 */
@Component
@RequiredArgsConstructor
public class WebhookCallbackTokens {

    private static final int MIN_TOKEN_BYTES = 16;

    private final EncryptionService encryptionService;
    private final WorkflowApiProperties apiProperties;
    private final SecureRandom secureRandom = new SecureRandom();

    /** Issues a token when the registration has none. Existing tokens are kept stable. */
    public void ensureToken(TriggerRegistration registration) {
        if (registration.getCallbackTokenHash() != null && registration.getCallbackTokenEncrypted() != null) {
            return;
        }
        String token = generateToken();
        registration.setCallbackTokenHash(hash(token));
        registration.setCallbackTokenEncrypted(encryptionService.encrypt(token));
    }

    /** Returns the plaintext token, or empty for a legacy registration that was never synced. */
    public Optional<String> reveal(TriggerRegistration registration) {
        String encrypted = registration.getCallbackTokenEncrypted();
        if (encrypted == null || encrypted.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(encryptionService.decrypt(encrypted));
    }

    /** Lookup key for a presented token. Tokens are high-entropy, so a fast hash is sufficient. */
    public String hash(String token) {
        return DataTransformUtils.sha256Hex(token);
    }

    private String generateToken() {
        byte[] bytes = new byte[Math.max(MIN_TOKEN_BYTES, apiProperties.getWebhook().getTokenLength())];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
