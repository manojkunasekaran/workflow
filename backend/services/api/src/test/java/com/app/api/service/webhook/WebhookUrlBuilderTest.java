package com.app.api.service.webhook;

import com.app.api.config.properties.WorkflowApiProperties;
import com.app.common.entity.TriggerRegistration;
import com.app.crypto.util.EncryptionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WebhookUrlBuilderTest {

    @Mock
    private EncryptionService encryptionService;

    @Test
    void buildCallbackUrl_usesTokenInPathAndStripsTrailingSlash() {
        WorkflowApiProperties properties = new WorkflowApiProperties();
        properties.getWebhook().setPublicBaseUrl("https://api.example.com/rest/");
        WebhookCallbackTokens tokens = new WebhookCallbackTokens(encryptionService, properties);
        WebhookUrlBuilder builder = new WebhookUrlBuilder(properties, tokens);
        TriggerRegistration registration = TriggerRegistration.builder()
                .callbackTokenEncrypted("enc-token").build();
        when(encryptionService.decrypt("enc-token")).thenReturn("tok-abc");

        Optional<String> url = builder.buildCallbackUrl(registration);

        assertEquals(Optional.of("https://api.example.com/rest/webhook-events/tok-abc"), url);
    }

    @Test
    void buildCallbackUrl_returnsEmptyForLegacyRegistrationWithoutToken() {
        WorkflowApiProperties properties = new WorkflowApiProperties();
        WebhookUrlBuilder builder = new WebhookUrlBuilder(
                properties, new WebhookCallbackTokens(encryptionService, properties));

        Optional<String> url = builder.buildCallbackUrl(TriggerRegistration.builder().id("reg-1").build());

        assertFalse(url.isPresent());
    }

    @Test
    void publicUrlFor_rejectsBlankToken() {
        WorkflowApiProperties properties = new WorkflowApiProperties();
        WebhookUrlBuilder builder = new WebhookUrlBuilder(
                properties, new WebhookCallbackTokens(encryptionService, properties));

        assertThrows(IllegalArgumentException.class, () -> builder.publicUrlFor(" "));
    }
}
