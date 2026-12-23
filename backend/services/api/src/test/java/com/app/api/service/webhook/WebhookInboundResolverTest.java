package com.app.api.service.webhook;

import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.exception.WebhookInboundException;
import com.app.common.constant.TriggerRegistrationStatus;
import com.app.common.entity.TriggerRegistration;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookConfig;
import com.app.common.model.trigger.WebhookInboundConfig;
import com.app.common.model.trigger.WebhookVerificationMode;
import com.app.crypto.util.EncryptionService;
import com.app.persistence.repository.TriggerRegistrationRepository;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WebhookInboundResolverTest {

    @Mock
    private TriggerRegistrationRepository registrationRepository;

    @Mock
    private WorkflowDefinitionRepository definitionRepository;

    @Mock
    private EncryptionService encryptionService;

    private WorkflowApiProperties properties;
    private WebhookCallbackTokens tokens;
    private WebhookInboundResolver resolver;

    @BeforeEach
    void setUp() {
        properties = new WorkflowApiProperties();
        tokens = new WebhookCallbackTokens(encryptionService, properties);
        resolver = new WebhookInboundResolver(registrationRepository, definitionRepository, tokens, properties);
    }

    @Test
    void knownToken_resolvesRegistration() {
        stubRegistrationByToken("tok-1", registration(null), definition(WebhookVerificationMode.HMAC_SHA256));

        WebhookInboundResolver.ResolvedWebhookInbound resolved = resolver.resolve("tok-1");

        assertEquals("wf-1", resolved.getDefinition().getId());
    }

    @Test
    void unknownToken_isNotFound_andNeverFallsBackToWorkflowIdByDefault() {
        when(registrationRepository.findByCallbackTokenHash(tokens.hash("wf-1"))).thenReturn(Optional.empty());

        WebhookInboundException ex = assertThrows(WebhookInboundException.class, () -> resolver.resolve("wf-1"));

        assertEquals(HttpStatus.NOT_FOUND, ex.getStatus());
        verify(registrationRepository, never()).findByWorkflowDefinitionId(anyString());
    }

    @Test
    void legacyWorkflowId_resolvesOnlyWhenEnabledForVerifiedUnmigratedRegistration() {
        properties.getWebhook().setAllowLegacyWorkflowIdUrls(true);
        when(registrationRepository.findByCallbackTokenHash(tokens.hash("wf-1"))).thenReturn(Optional.empty());
        when(registrationRepository.findByWorkflowDefinitionId("wf-1"))
                .thenReturn(Optional.of(registration(null)));
        when(definitionRepository.findById("wf-1"))
                .thenReturn(Optional.of(definition(WebhookVerificationMode.HMAC_SHA256)));

        WebhookInboundResolver.ResolvedWebhookInbound resolved = resolver.resolve("wf-1");

        assertEquals("wf-1", resolved.getRegistration().getWorkflowDefinitionId());
    }

    @Test
    void legacyWorkflowId_neverReachesOpenWebhook() {
        properties.getWebhook().setAllowLegacyWorkflowIdUrls(true);
        when(registrationRepository.findByCallbackTokenHash(tokens.hash("wf-1"))).thenReturn(Optional.empty());
        when(registrationRepository.findByWorkflowDefinitionId("wf-1"))
                .thenReturn(Optional.of(registration(null)));
        when(definitionRepository.findById("wf-1"))
                .thenReturn(Optional.of(definition(WebhookVerificationMode.NONE)));

        WebhookInboundException ex = assertThrows(WebhookInboundException.class, () -> resolver.resolve("wf-1"));

        assertEquals(HttpStatus.NOT_FOUND, ex.getStatus());
    }

    @Test
    void legacyWorkflowId_rejectedForRegistrationThatHasAToken() {
        properties.getWebhook().setAllowLegacyWorkflowIdUrls(true);
        when(registrationRepository.findByCallbackTokenHash(tokens.hash("wf-1"))).thenReturn(Optional.empty());
        when(registrationRepository.findByWorkflowDefinitionId("wf-1"))
                .thenReturn(Optional.of(registration("some-hash")));

        assertThrows(WebhookInboundException.class, () -> resolver.resolve("wf-1"));
    }

    private void stubRegistrationByToken(String token, TriggerRegistration registration, WorkflowDefinition definition) {
        when(registrationRepository.findByCallbackTokenHash(tokens.hash(token))).thenReturn(Optional.of(registration));
        when(definitionRepository.findById("wf-1")).thenReturn(Optional.of(definition));
    }

    private static TriggerRegistration registration(String callbackTokenHash) {
        return TriggerRegistration.builder()
                .id("reg-1")
                .workflowDefinitionId("wf-1")
                .triggerType(TriggerType.WEBHOOK)
                .status(TriggerRegistrationStatus.ACTIVE)
                .callbackTokenHash(callbackTokenHash)
                .build();
    }

    private static WorkflowDefinition definition(WebhookVerificationMode mode) {
        WorkflowDefinition definition = new WorkflowDefinition();
        definition.setId("wf-1");
        definition.setOrganizationId("org-1");
        definition.setTrigger(TriggerConfig.builder()
                .type(TriggerType.WEBHOOK)
                .webhook(WebhookConfig.builder()
                        .inbound(WebhookInboundConfig.builder().verificationMode(mode).build())
                        .build())
                .build());
        return definition;
    }
}
