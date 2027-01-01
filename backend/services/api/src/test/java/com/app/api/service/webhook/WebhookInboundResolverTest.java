package com.app.api.service.webhook;

import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.exception.WebhookInboundException;
import com.app.common.constant.TriggerRegistrationStatus;
import com.app.common.entity.TriggerRegistration;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookConfig;
import com.app.common.model.trigger.WebhookInboundConfig;
import com.app.common.model.trigger.WebhookVerificationMode;
import com.app.crypto.util.EncryptionService;
import com.app.persistence.repository.TriggerRegistrationRepository;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowVersionRepository;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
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
    private WorkflowVersionRepository versionRepository;

    @Mock
    private EncryptionService encryptionService;

    private WorkflowApiProperties properties;
    private WebhookCallbackTokens tokens;
    private WebhookInboundResolver resolver;

    @BeforeEach
    void setUp() {
        properties = new WorkflowApiProperties();
        tokens = new WebhookCallbackTokens(encryptionService, properties);
        resolver = new WebhookInboundResolver(
                registrationRepository,
                definitionRepository,
                versionRepository,
                new WorkflowVersionSnapshotMapper(),
                tokens,
                properties);
    }

    @Test
    void knownToken_resolvesRegistration() {
        stubRegistrationByToken("tok-1", registration(null), definition(WebhookVerificationMode.HMAC_SHA256));

        WebhookInboundResolver.ResolvedWebhookInbound resolved = resolver.resolve("tok-1");

        assertEquals("wf-1", resolved.getDefinition().getId());
    }

    @Test
    void knownToken_publishedWorkflowResolvesPinnedVersionSnapshot() {
        WorkflowDefinition draft = definition(WebhookVerificationMode.HMAC_SHA256);
        draft.setStatus(WorkflowStatus.PUBLISHED);
        draft.setPublishedVersion(2);
        draft.setTrigger(TriggerConfig.builder().type(TriggerType.MANUAL).build());

        WorkflowVersion v2 = WorkflowVersion.builder()
                .organizationId("org-1")
                .workflowDefinitionId("wf-1")
                .version(2)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .trigger(definition(WebhookVerificationMode.HMAC_SHA256).getTrigger())
                .build();

        when(registrationRepository.findByCallbackTokenHash(tokens.hash("tok-pub")))
                .thenReturn(Optional.of(registration(null)));
        when(definitionRepository.findById("wf-1")).thenReturn(Optional.of(draft));
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-1", "wf-1", 2))
                .thenReturn(Optional.of(v2));

        WebhookInboundResolver.ResolvedWebhookInbound resolved = resolver.resolve("tok-pub");

        assertEquals(2, resolved.getDefinition().getPublishedVersion());
        assertEquals(TriggerType.WEBHOOK, resolved.getTriggerType());
    }

    @Test
    void knownTokenAndPublishedHistoricalAcceptanceCannotResolveUnsignedIngress() {
        WorkflowDefinition draft = definition(WebhookVerificationMode.HMAC_SHA256);
        draft.setStatus(WorkflowStatus.PUBLISHED);
        draft.setPublishedVersion(2);
        WorkflowDefinition unsigned = definition(WebhookVerificationMode.NONE);
        unsigned.getTrigger().getWebhook().getInbound().setOpenAcceptedBy("historical");
        unsigned.getTrigger().getWebhook().getInbound().setOpenAcceptedAt(java.time.Instant.now());
        WorkflowVersion snapshot = WorkflowVersion.builder().organizationId("org-1").workflowDefinitionId("wf-1")
                .version(2).snapshotType(WorkflowVersionSnapshotType.PUBLISHED).trigger(unsigned.getTrigger()).build();
        stubRegistrationByToken("synthetic-open", registration(null), draft);
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-1", "wf-1", 2))
                .thenReturn(Optional.of(snapshot));
        WebhookInboundException ex = assertThrows(WebhookInboundException.class, () -> resolver.resolve("synthetic-open"));
        assertEquals(HttpStatus.NOT_FOUND, ex.getStatus());
        assertEquals("Webhook not found", ex.getMessage());
    }

    @Test
    void knownToken_draftWorkflowRejectedWith404() {
        WorkflowDefinition draft = definition(WebhookVerificationMode.HMAC_SHA256);
        draft.setStatus(WorkflowStatus.DRAFT);
        stubRegistrationByToken("tok-draft", registration(null), draft);

        WebhookInboundException ex = assertThrows(WebhookInboundException.class, () -> resolver.resolve("tok-draft"));

        assertEquals(HttpStatus.NOT_FOUND, ex.getStatus());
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
    void challengeRequiresRandomCallbackCapabilityEvenWhenLegacyWorkflowIdsEnabled() {
        properties.getWebhook().setAllowLegacyWorkflowIdUrls(true);
        when(registrationRepository.findByCallbackTokenHash(tokens.hash("wf-1"))).thenReturn(Optional.empty());
        WebhookInboundException ex = assertThrows(WebhookInboundException.class, () -> resolver.resolveChallenge("wf-1"));
        assertEquals(HttpStatus.NOT_FOUND, ex.getStatus());
        assertEquals("Webhook not found", ex.getMessage());
        verify(registrationRepository, never()).findByWorkflowDefinitionId(anyString());
        org.mockito.Mockito.verifyNoInteractions(definitionRepository, versionRepository);
    }

    @Test
    void challengeCallbackHashMustMatchPresentedCapability() {
        String token = com.app.api.service.auth.AuthTokens.newToken();
        stubRegistrationByToken(token, registration(tokens.hash(token)), definition(WebhookVerificationMode.CHALLENGE));
        assertEquals(WebhookVerificationMode.CHALLENGE, resolver.resolveChallenge(token).getInbound().effectiveVerificationMode());
        when(registrationRepository.findByCallbackTokenHash(tokens.hash(token)))
                .thenReturn(Optional.of(registration("a".repeat(64))));
        WebhookInboundException ex = assertThrows(WebhookInboundException.class, () -> resolver.resolveChallenge(token));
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

    @Test
    void knownTokenRejectsBackupAndMismatchedPublishedPinWithoutDraftFallback() {
        WorkflowDefinition draft = definition(WebhookVerificationMode.HMAC_SHA256);
        draft.setStatus(WorkflowStatus.PUBLISHED);
        draft.setPublishedVersion(2);
        WorkflowVersion backup = WorkflowVersion.builder()
                .organizationId("org-1").workflowDefinitionId("wf-1").version(2)
                .snapshotType(WorkflowVersionSnapshotType.PRE_RESTORE_BACKUP)
                .trigger(draft.getTrigger()).build();
        WorkflowVersion wrongVersion = WorkflowVersion.builder()
                .organizationId("org-1").workflowDefinitionId("wf-1").version(3)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .trigger(draft.getTrigger()).build();
        stubRegistrationByToken("tok-pub", registration(null), draft);
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-1", "wf-1", 2))
                .thenReturn(Optional.of(backup), Optional.of(wrongVersion));

        for (int attempt = 0; attempt < 2; attempt++) {
            WebhookInboundException ex = assertThrows(WebhookInboundException.class,
                    () -> resolver.resolve("tok-pub"));
            assertEquals(HttpStatus.NOT_FOUND, ex.getStatus());
            assertEquals("Webhook not found", ex.getMessage());
        }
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
