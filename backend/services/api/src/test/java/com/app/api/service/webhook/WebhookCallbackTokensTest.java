package com.app.api.service.webhook;

import com.app.api.config.properties.WorkflowApiProperties;
import com.app.common.entity.TriggerRegistration;
import com.app.crypto.util.EncryptionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WebhookCallbackTokensTest {

    @Mock
    private EncryptionService encryptionService;

    @Test
    void ensureToken_issuesHashedAndEncryptedToken() {
        WorkflowApiProperties properties = new WorkflowApiProperties();
        WebhookCallbackTokens tokens = new WebhookCallbackTokens(encryptionService, properties);
        when(encryptionService.encrypt(anyString())).thenReturn("enc");
        TriggerRegistration registration = TriggerRegistration.builder().id("reg-1").build();

        tokens.ensureToken(registration);

        assertNotNull(registration.getCallbackTokenHash());
        assertEquals("enc", registration.getCallbackTokenEncrypted());
        assertEquals(64, registration.getCallbackTokenHash().length());
    }

    @Test
    void ensureToken_keepsExistingToken() {
        WorkflowApiProperties properties = new WorkflowApiProperties();
        WebhookCallbackTokens tokens = new WebhookCallbackTokens(encryptionService, properties);
        TriggerRegistration registration = TriggerRegistration.builder()
                .callbackTokenHash("hash").callbackTokenEncrypted("enc").build();

        tokens.ensureToken(registration);

        assertEquals("hash", registration.getCallbackTokenHash());
        assertEquals("enc", registration.getCallbackTokenEncrypted());
    }

    @Test
    void ensureToken_generatesDistinctTokensWithAtLeast16Bytes() {
        WorkflowApiProperties properties = new WorkflowApiProperties();
        properties.getWebhook().setTokenLength(4);
        WebhookCallbackTokens tokens = new WebhookCallbackTokens(encryptionService, properties);
        when(encryptionService.encrypt(anyString())).thenReturn("enc");
        TriggerRegistration first = TriggerRegistration.builder().build();
        TriggerRegistration second = TriggerRegistration.builder().build();

        tokens.ensureToken(first);
        tokens.ensureToken(second);

        assertNotEquals(first.getCallbackTokenHash(), second.getCallbackTokenHash());
    }

    @Test
    void reveal_returnsEmptyWithoutStoredToken() {
        WebhookCallbackTokens tokens = new WebhookCallbackTokens(encryptionService, new WorkflowApiProperties());

        assertFalse(tokens.reveal(TriggerRegistration.builder().build()).isPresent());
    }

    @Test
    void hash_isStableForSameToken() {
        WebhookCallbackTokens tokens = new WebhookCallbackTokens(encryptionService, new WorkflowApiProperties());

        assertEquals(tokens.hash("abc"), tokens.hash("abc"));
        assertNotEquals("abc", tokens.hash("abc"));
    }
}
