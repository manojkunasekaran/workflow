package com.app.api.service.webhook;

import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.api.service.poll.PollHttpExecutor;
import com.app.api.service.poll.PollHttpResult;
import com.app.common.constant.TriggerRegistrationStatus;
import com.app.common.constant.TriggerWebhookEventType;
import com.app.common.entity.TriggerRegistration;
import com.app.common.entity.TriggerWebhookLog;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.exception.ValidationException;
import com.app.common.model.trigger.PollHttpConfig;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookConfig;
import com.app.common.model.trigger.WebhookDeliveryMode;
import com.app.crypto.util.EncryptionService;
import com.app.persistence.repository.TriggerRegistrationRepository;
import com.app.persistence.repository.TriggerWebhookLogRepository;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowVersionRepository;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WebhookSubscribeServiceTest {

    @Mock
    private WorkflowDefinitionRepository definitionRepository;
    @Mock
    private WorkflowVersionRepository versionRepository;
    @Mock
    private TriggerRegistrationRepository registrationRepository;
    @Mock
    private TriggerWebhookLogRepository webhookLogRepository;
    @Mock
    private PollHttpExecutor httpExecutor;
    @Mock
    private WebhookUrlBuilder webhookUrlBuilder;
    @Mock
    private EncryptionService encryptionService;

    private WebhookSubscribeService service;

    @BeforeEach
    void setUp() {
        WorkflowApiProperties properties = new WorkflowApiProperties();
        service = new WebhookSubscribeService(
                definitionRepository,
                versionRepository,
                new WorkflowVersionSnapshotMapper(),
                registrationRepository,
                webhookLogRepository,
                httpExecutor,
                webhookUrlBuilder,
                encryptionService,
                properties,
                new ObjectMapper());
    }

    @Test
    void onSync_callsSubscribeAndPersistsExternalId() {
        WorkflowDefinition definition = subscribeDefinition();
        TriggerRegistration registration = registration("reg-1", null, null);

        when(webhookUrlBuilder.buildCallbackUrl(any()))
                .thenReturn(java.util.Optional.of("https://api.example.com/rest/webhook-events/tok-1"));
        when(httpExecutor.execute(any(), any())).thenReturn(PollHttpResult.builder()
                .success(true)
                .statusCode(200)
                .durationMs(50L)
                .body(Map.of("id", "vendor-sub-99"))
                .build());
        when(registrationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(webhookLogRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.onSync(definition, registration);

        verify(httpExecutor).execute(any(), any());
        assertEquals("vendor-sub-99", registration.getExternalSubscriptionId());
        assertEquals(0, registration.getConsecutiveFailures());
        assertNotNull(registration.getConfigFingerprint());

        ArgumentCaptor<TriggerWebhookLog> logCaptor = ArgumentCaptor.forClass(TriggerWebhookLog.class);
        verify(webhookLogRepository).save(logCaptor.capture());
        assertEquals(TriggerWebhookEventType.SUBSCRIBE, logCaptor.getValue().getEventType());
    }

    @Test
    void onSync_skipsSubscribeWhenFingerprintUnchanged() {
        WorkflowDefinition definition = subscribeDefinition();
        TriggerRegistration registration = registration("reg-1", null, null);

        when(webhookUrlBuilder.buildCallbackUrl(any()))
                .thenReturn(java.util.Optional.of("https://api.example.com/rest/webhook-events/tok-1"));
        when(httpExecutor.execute(any(), any())).thenReturn(PollHttpResult.builder()
                .success(true)
                .statusCode(200)
                .durationMs(50L)
                .body(Map.of("id", "vendor-sub-existing"))
                .build());
        when(registrationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(webhookLogRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.onSync(definition, registration);
        String fingerprint = registration.getConfigFingerprint();

        TriggerRegistration unchanged = registration("reg-1", "vendor-sub-existing", fingerprint);
        service.onSync(definition, unchanged);

        verify(httpExecutor, times(1)).execute(any(), any());
    }

    @Test
    void onDeactivate_callsUnsubscribeAndClearsExternalId() {
        WorkflowDefinition definition = subscribeDefinition();
        TriggerRegistration registration = registration("reg-1", "vendor-sub-99", "fp-1");

        when(definitionRepository.findById("def-1")).thenReturn(Optional.of(definition));
        when(webhookUrlBuilder.buildCallbackUrl(any()))
                .thenReturn(java.util.Optional.of("https://api.example.com/rest/webhook-events/tok-1"));
        when(httpExecutor.execute(any(), any())).thenReturn(PollHttpResult.builder()
                .success(true)
                .statusCode(200)
                .durationMs(30L)
                .build());
        when(registrationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(webhookLogRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.onDeactivate(registration);

        verify(httpExecutor).execute(any(), any());
        assertNull(registration.getExternalSubscriptionId());
        assertNull(registration.getConfigFingerprint());

        ArgumentCaptor<TriggerWebhookLog> logCaptor = ArgumentCaptor.forClass(TriggerWebhookLog.class);
        verify(webhookLogRepository).save(logCaptor.capture());
        assertEquals(TriggerWebhookEventType.UNSUBSCRIBE, logCaptor.getValue().getEventType());
    }

    @Test
    void onDeactivate_usesPublishedSnapshotWhenDraftChangedToManual() {
        WorkflowDefinition draftManual = new WorkflowDefinition();
        draftManual.setId("def-1");
        draftManual.setOrganizationId("org-1");
        draftManual.setStatus(WorkflowStatus.PUBLISHED);
        draftManual.setPublishedVersion(1);
        draftManual.setTrigger(TriggerConfig.builder().type(TriggerType.MANUAL).build());

        WorkflowVersion v1 = WorkflowVersion.builder()
                .organizationId("org-1")
                .workflowDefinitionId("def-1")
                .version(1)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .trigger(subscribeDefinition().getTrigger())
                .build();

        TriggerRegistration registration = registration("reg-1", "vendor-sub-99", "fp-1");

        when(definitionRepository.findById("def-1")).thenReturn(Optional.of(draftManual));
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-1", "def-1", 1))
                .thenReturn(Optional.of(v1));
        when(webhookUrlBuilder.buildCallbackUrl(any()))
                .thenReturn(Optional.of("https://api.example.com/rest/webhook-events/tok-1"));
        when(httpExecutor.execute(any(), any())).thenReturn(PollHttpResult.builder()
                .success(true)
                .statusCode(200)
                .durationMs(20L)
                .build());
        when(registrationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(webhookLogRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.onDeactivate(registration);

        verify(httpExecutor).execute(any(), any());
        assertNull(registration.getExternalSubscriptionId());
    }

    @Test
    void onDeactivate_scansPriorPublishedSnapshotsWhenV2PassiveOrManualAlreadySaved() {
        WorkflowDefinition draftManualV2 = new WorkflowDefinition();
        draftManualV2.setId("def-1");
        draftManualV2.setOrganizationId("org-1");
        draftManualV2.setStatus(WorkflowStatus.PUBLISHED);
        draftManualV2.setPublishedVersion(3);
        draftManualV2.setTrigger(TriggerConfig.builder()
                .type(TriggerType.WEBHOOK)
                .webhook(WebhookConfig.builder().deliveryMode(WebhookDeliveryMode.PASSIVE).active(true).build())
                .build());

        WorkflowVersion v3Passive = WorkflowVersion.builder()
                .organizationId("org-1")
                .workflowDefinitionId("def-1")
                .version(3)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .trigger(draftManualV2.getTrigger())
                .build();

        WorkflowDefinition v2SubscribeDef = subscribeDefinition();
        v2SubscribeDef.getTrigger().getWebhook().getUnsubscribeHttp()
                .setUrl("https://vendor.example.com/v2/unsubscribe/{{subscriptionId}}");
        String fpV2 = WebhookSubscribeService.computeFingerprint(
                v2SubscribeDef.getTrigger().getWebhook(), new ObjectMapper());

        WorkflowVersion v2Subscribe = WorkflowVersion.builder()
                .organizationId("org-1")
                .workflowDefinitionId("def-1")
                .version(2)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .trigger(v2SubscribeDef.getTrigger())
                .build();

        WorkflowVersion v1Subscribe = WorkflowVersion.builder()
                .organizationId("org-1")
                .workflowDefinitionId("def-1")
                .version(1)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .trigger(subscribeDefinition().getTrigger())
                .build();

        TriggerRegistration registration = registration("reg-1", "vendor-sub-v2", fpV2);

        when(definitionRepository.findById("def-1")).thenReturn(Optional.of(draftManualV2));
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-1", "def-1", 3))
                .thenReturn(Optional.of(v3Passive));
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndSnapshotTypeOrderByVersionDesc(
                eq("org-1"), eq("def-1"), eq(WorkflowVersionSnapshotType.PUBLISHED), eq(PageRequest.of(0, 20))))
                .thenReturn(new PageImpl<>(List.of(v3Passive, v1Subscribe, v2Subscribe)));
        when(webhookUrlBuilder.buildCallbackUrl(any()))
                .thenReturn(Optional.of("https://api.example.com/rest/webhook-events/tok-1"));
        when(httpExecutor.execute(any(), any())).thenReturn(PollHttpResult.builder()
                .success(true)
                .statusCode(200)
                .durationMs(25L)
                .build());
        when(registrationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(webhookLogRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.onDeactivate(registration);

        ArgumentCaptor<PollHttpConfig> httpCaptor = ArgumentCaptor.forClass(PollHttpConfig.class);
        verify(httpExecutor).execute(httpCaptor.capture(), eq("org-1"));
        assertEquals("https://vendor.example.com/v2/unsubscribe/vendor-sub-v2", httpCaptor.getValue().getUrl());
        assertNull(registration.getExternalSubscriptionId());
        assertNull(registration.getConfigFingerprint());
    }

    @Test
    void getSubscribeLogs_rejectsUnsupportedSortField() {
        when(registrationRepository.findByWorkflowDefinitionId("def-1"))
                .thenReturn(Optional.of(registration("reg-1", null, null)));

        org.junit.jupiter.api.Assertions.assertThrows(ValidationException.class, () -> service.getSubscribeLogs(
                "def-1", PageRequest.of(0, 20, Sort.by(Sort.Direction.DESC, "$where"))));
    }

    @Test
    void failedSubscribeWritesOnlyClassifiedDiagnosticToRegistrationAndLifecycleLog() {
        WorkflowDefinition definition = subscribeDefinition();
        TriggerRegistration registration = registration("reg-failure", null, null);
        PollHttpExecutor actual = new PollHttpExecutor(
                org.mockito.Mockito.mock(com.app.api.service.auth.CredentialAuthResolver.class),
                new ObjectMapper(), new WorkflowSecurityProperties());
        // Synthetic malformed URI is denied by the outbound guard before any network access.
        PollHttpResult failed = actual.execute(PollHttpConfig.builder()
                .url("http://127.0.0.1:1/{synthetic-callback-secret}").method("GET").build(), "org-1");
        assertFalse(failed.isSuccess());
        assertEquals("Outbound destination is not allowed", failed.getError());

        when(webhookUrlBuilder.buildCallbackUrl(any()))
                .thenReturn(Optional.of("https://api.example.com/rest/webhook-events/synthetic-callback-secret"));
        when(httpExecutor.execute(any(), any())).thenReturn(failed);
        when(registrationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(webhookLogRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.onSync(definition, registration);

        assertNull(registration.getExternalSubscriptionId());
        assertEquals("Outbound destination is not allowed", registration.getLastErrorMessage());
        ArgumentCaptor<TriggerWebhookLog> logCaptor = ArgumentCaptor.forClass(TriggerWebhookLog.class);
        verify(webhookLogRepository).save(logCaptor.capture());
        TriggerWebhookLog log = logCaptor.getValue();
        assertFalse(log.isSuccess());
        assertEquals(TriggerWebhookEventType.SUBSCRIBE, log.getEventType());
        assertEquals("Outbound destination is not allowed", log.getError());
    }

    private WorkflowDefinition subscribeDefinition() {
        WorkflowDefinition definition = new WorkflowDefinition();
        definition.setId("def-1");
        definition.setTrigger(TriggerConfig.builder()
                .type(TriggerType.WEBHOOK)
                .webhook(WebhookConfig.builder()
                        .deliveryMode(WebhookDeliveryMode.SUBSCRIBE)
                        .active(true)
                        .subscriptionIdPath("$.id")
                        .subscribeHttp(PollHttpConfig.builder()
                                .url("https://vendor.example.com/subscribe")
                                .method("POST")
                                .body("{\"callback\":\"{{callbackUrl}}\"}")
                                .build())
                        .unsubscribeHttp(PollHttpConfig.builder()
                                .url("https://vendor.example.com/unsubscribe/{{subscriptionId}}")
                                .method("DELETE")
                                .build())
                        .build())
                .build());
        return definition;
    }

    private TriggerRegistration registration(String id, String externalId, String fingerprint) {
        return TriggerRegistration.builder()
                .id(id)
                .workflowDefinitionId("def-1")
                .triggerType(TriggerType.WEBHOOK)
                .status(TriggerRegistrationStatus.ACTIVE)
                .externalSubscriptionId(externalId)
                .configFingerprint(fingerprint)
                .build();
    }
}
