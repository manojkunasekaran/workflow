package com.app.api.service.webhook;

import com.app.common.exception.ValidationException;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookConfig;
import com.app.common.model.trigger.WebhookInboundConfig;
import com.app.common.model.trigger.WebhookVerificationMode;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class WebhookOpenModeGuardTest {
    private static final String ORG_ID = "org-1";
    private final WebhookOpenModeGuard guard = new WebhookOpenModeGuard();

    @Test
    void verifiedModeClearsSubmittedAcceptance() {
        WebhookInboundConfig inbound = inbound(WebhookVerificationMode.HMAC_SHA256);
        inbound.setOpenAcceptedBy("forged");
        inbound.setOpenAcceptedAt(Instant.now());
        guard.apply(ORG_ID, null, trigger(inbound));
        assertNull(inbound.getOpenAcceptedBy());
        assertNull(inbound.getOpenAcceptedAt());
    }

    @Test
    void newOpenModeRejectedWithoutCreatingAcceptance() {
        WebhookInboundConfig inbound = inbound(WebhookVerificationMode.NONE);
        ValidationException error = assertThrows(ValidationException.class,
                () -> guard.apply(ORG_ID, null, trigger(inbound)));
        assertEquals(WebhookOpenModeGuard.OPEN_NOT_ALLOWED_MESSAGE, error.getMessage());
        assertNull(inbound.getOpenAcceptedAt());
    }

    @Test
    void oldAcceptanceDoesNotAuthorizeSavePublishOrRestoreAndIsNotSilentlyErased() {
        WebhookInboundConfig previous = inbound(WebhookVerificationMode.NONE);
        previous.setOpenAcceptedBy("historical");
        previous.setOpenAcceptedAt(Instant.parse("2026-01-01T00:00:00Z"));
        WebhookInboundConfig next = inbound(WebhookVerificationMode.NONE);
        assertThrows(ValidationException.class, () -> guard.apply(ORG_ID, trigger(previous), trigger(next)));
        assertEquals("historical", previous.getOpenAcceptedBy());
        assertNotNull(previous.getOpenAcceptedAt());
        assertNull(next.getOpenAcceptedAt());
    }

    @Test
    void nonWebhookTriggerIsIgnored() {
        assertDoesNotThrow(() -> guard.apply(ORG_ID, null, TriggerConfig.builder().type(TriggerType.POLL).build()));
    }

    private static WebhookInboundConfig inbound(WebhookVerificationMode mode) {
        return WebhookInboundConfig.builder().verificationMode(mode).build();
    }
    private static TriggerConfig trigger(WebhookInboundConfig inbound) {
        return TriggerConfig.builder().type(TriggerType.WEBHOOK)
                .webhook(WebhookConfig.builder().inbound(inbound).build()).build();
    }
}
