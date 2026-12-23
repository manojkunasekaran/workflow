package com.app.api.service.webhook;

import com.app.api.context.AuthContext;
import com.app.api.service.settings.OrgWebhookSettingsService;
import com.app.common.exception.ValidationException;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookConfig;
import com.app.common.model.trigger.WebhookInboundConfig;
import com.app.common.model.trigger.WebhookVerificationMode;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WebhookOpenModeGuardTest {

    private static final String ORG_ID = "org-1";

    @Mock
    private OrgWebhookSettingsService orgWebhookSettingsService;

    private WebhookOpenModeGuard guard;

    @AfterEach
    void clearAuth() {
        AuthContext.clear();
    }

    @Test
    void verifiedMode_clearsAnySubmittedAcceptance() {
        WebhookInboundConfig inbound = inbound(WebhookVerificationMode.HMAC_SHA256);
        inbound.setOpenAcceptedBy("forged");
        inbound.setOpenAcceptedAt(Instant.now());
        guard = new WebhookOpenModeGuard(orgWebhookSettingsService);

        guard.apply(ORG_ID, null, trigger(inbound));

        assertNull(inbound.getOpenAcceptedBy());
        assertNull(inbound.getOpenAcceptedAt());
    }

    @Test
    void openMode_rejectedWhenOrganizationDisallowsIt() {
        when(orgWebhookSettingsService.isOpenWebhooksAllowed(ORG_ID)).thenReturn(false);
        guard = new WebhookOpenModeGuard(orgWebhookSettingsService);
        WebhookInboundConfig inbound = inbound(WebhookVerificationMode.NONE);

        assertThrows(ValidationException.class, () -> guard.apply(ORG_ID, null, trigger(inbound)));
        assertNull(inbound.getOpenAcceptedAt());
    }

    @Test
    void openMode_newSelection_recordsCurrentUserAndTime() {
        when(orgWebhookSettingsService.isOpenWebhooksAllowed(ORG_ID)).thenReturn(true);
        ObjectId userId = new ObjectId();
        AuthContext.set(userId, "session-1", false);
        guard = new WebhookOpenModeGuard(orgWebhookSettingsService);
        WebhookInboundConfig inbound = inbound(WebhookVerificationMode.NONE);

        guard.apply(ORG_ID, null, trigger(inbound));

        assertEquals(userId.toHexString(), inbound.getOpenAcceptedBy());
        assertNotNull(inbound.getOpenAcceptedAt());
    }

    @Test
    void openMode_stayingOpen_keepsOriginalAcceptance() {
        when(orgWebhookSettingsService.isOpenWebhooksAllowed(ORG_ID)).thenReturn(true);
        Instant acceptedAt = Instant.parse("2026-01-01T00:00:00Z");
        WebhookInboundConfig previous = inbound(WebhookVerificationMode.NONE);
        previous.setOpenAcceptedBy("user-original");
        previous.setOpenAcceptedAt(acceptedAt);
        WebhookInboundConfig next = inbound(WebhookVerificationMode.NONE);
        guard = new WebhookOpenModeGuard(orgWebhookSettingsService);

        // No AuthContext is set: the original acceptance must be reused without reading the caller.
        guard.apply(ORG_ID, trigger(previous), trigger(next));

        assertEquals("user-original", next.getOpenAcceptedBy());
        assertEquals(acceptedAt, next.getOpenAcceptedAt());
    }

    @Test
    void nonWebhookTrigger_isIgnored() {
        guard = new WebhookOpenModeGuard(orgWebhookSettingsService);

        guard.apply(ORG_ID, null, TriggerConfig.builder().type(TriggerType.POLL).build());

        verifyNoInteractions(orgWebhookSettingsService);
    }

    private static WebhookInboundConfig inbound(WebhookVerificationMode mode) {
        return WebhookInboundConfig.builder().verificationMode(mode).build();
    }

    private static TriggerConfig trigger(WebhookInboundConfig inbound) {
        return TriggerConfig.builder()
                .type(TriggerType.WEBHOOK)
                .webhook(WebhookConfig.builder().inbound(inbound).build())
                .build();
    }
}
