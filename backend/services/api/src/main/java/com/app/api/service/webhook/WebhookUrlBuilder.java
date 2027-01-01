package com.app.api.service.webhook;

import com.app.api.config.properties.WorkflowApiProperties;
import com.app.common.entity.TriggerRegistration;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * Builds the public inbound webhook URL from a registration's callback token.
 */
@Component
public class WebhookUrlBuilder {

    private final WorkflowApiProperties apiProperties;
    private final WebhookCallbackTokens callbackTokens;

    public WebhookUrlBuilder(WorkflowApiProperties apiProperties, WebhookCallbackTokens callbackTokens) {
        this.apiProperties = apiProperties;
        this.callbackTokens = callbackTokens;
    }

    /**
     * Returns the callback URL, or empty when the registration has no token yet
     * (a legacy registration that has not been re-synced).
     */
    public Optional<String> buildCallbackUrl(TriggerRegistration registration) {
        return callbackTokens.reveal(registration).map(this::publicUrlFor);
    }

    String publicUrlFor(String callbackToken) {
        if (callbackToken == null || callbackToken.isBlank()) {
            throw new IllegalArgumentException("callbackToken is required");
        }
        String base = apiProperties.getWebhook().getPublicBaseUrl();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + "/webhook-events/" + callbackToken;
    }
}
