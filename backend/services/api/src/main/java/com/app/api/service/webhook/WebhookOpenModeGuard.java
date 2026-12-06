package com.app.api.service.webhook;

import com.app.api.context.AuthContext;
import com.app.api.service.settings.OrgWebhookSettingsService;
import com.app.common.exception.ValidationException;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookConfig;
import com.app.common.model.trigger.WebhookInboundConfig;
import com.app.common.model.trigger.WebhookVerificationMode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Enforces the open (NONE) webhook policy when a workflow trigger is saved.
 *
 * <p>Choosing NONE is rejected unless the organization allows open webhooks. The acceptance
 * (who and when) is stamped on the server, so a client cannot forge it. An existing acceptance is
 * kept when the workflow stays in NONE mode. Any verified mode clears the acceptance.
 */
@Component
@RequiredArgsConstructor
public class WebhookOpenModeGuard {

    static final String OPEN_NOT_ALLOWED_MESSAGE =
            "Open (unverified) webhooks are disabled for this organization. "
                    + "An organization administrator can enable them in organization settings, "
                    + "or choose a verified mode.";

    private final OrgWebhookSettingsService orgWebhookSettingsService;

    /**
     * Applies the policy to {@code next} in place.
     *
     * @param organizationId organization that owns the workflow
     * @param previous       trigger currently stored, or null for a new workflow
     * @param next           trigger being saved; its acceptance fields are overwritten
     */
    public void apply(String organizationId, TriggerConfig previous, TriggerConfig next) {
        WebhookInboundConfig inbound = inboundOf(next);
        if (inbound == null) {
            return;
        }
        if (inbound.effectiveVerificationMode() != WebhookVerificationMode.NONE) {
            inbound.setOpenAcceptedBy(null);
            inbound.setOpenAcceptedAt(null);
            return;
        }
        if (!orgWebhookSettingsService.isOpenWebhooksAllowed(organizationId)) {
            throw new ValidationException(OPEN_NOT_ALLOWED_MESSAGE);
        }

        WebhookInboundConfig previousInbound = inboundOf(previous);
        if (previousInbound != null
                && previousInbound.effectiveVerificationMode() == WebhookVerificationMode.NONE
                && previousInbound.getOpenAcceptedAt() != null) {
            inbound.setOpenAcceptedBy(previousInbound.getOpenAcceptedBy());
            inbound.setOpenAcceptedAt(previousInbound.getOpenAcceptedAt());
            return;
        }

        inbound.setOpenAcceptedBy(AuthContext.requireUserId().toHexString());
        inbound.setOpenAcceptedAt(Instant.now());
    }

    private WebhookInboundConfig inboundOf(TriggerConfig trigger) {
        if (trigger == null || trigger.getType() != TriggerType.WEBHOOK) {
            return null;
        }
        WebhookConfig webhook = trigger.getWebhook();
        return webhook != null ? webhook.getInbound() : null;
    }
}
