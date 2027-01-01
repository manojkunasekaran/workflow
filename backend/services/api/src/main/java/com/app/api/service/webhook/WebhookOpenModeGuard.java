package com.app.api.service.webhook;

import com.app.common.exception.ValidationException;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookConfig;
import com.app.common.model.trigger.WebhookInboundConfig;
import com.app.common.model.trigger.WebhookVerificationMode;
import org.springframework.stereotype.Component;

/**
 * Unsigned delivery is unavailable until coordinated authority, quota,
 * replay and canonical audit admission exist. Existing stored preferences
 * and historical acceptance metadata are not silently modified.
 */
@Component
public class WebhookOpenModeGuard {
    static final String OPEN_NOT_ALLOWED_MESSAGE =
            "Unsigned webhook delivery is unavailable. Choose a verified webhook mode.";

    /** Deny NONE on save/publish/restore; verified conversion clears stale acceptance on the new candidate. */
    public void apply(String organizationId, TriggerConfig previous, TriggerConfig next) {
        WebhookInboundConfig inbound = inboundOf(next);
        if (inbound == null) return;
        if (inbound.effectiveVerificationMode() == WebhookVerificationMode.NONE) {
            throw new ValidationException(OPEN_NOT_ALLOWED_MESSAGE);
        }
        inbound.setOpenAcceptedBy(null);
        inbound.setOpenAcceptedAt(null);
    }

    private WebhookInboundConfig inboundOf(TriggerConfig trigger) {
        if (trigger == null || trigger.getType() != TriggerType.WEBHOOK) return null;
        WebhookConfig webhook = trigger.getWebhook();
        return webhook != null ? webhook.getInbound() : null;
    }
}
