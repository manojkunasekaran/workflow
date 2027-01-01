package com.app.api.service.webhook;

import com.app.common.constant.TriggerRegistrationStatus;
import com.app.common.entity.TriggerRegistration;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.model.trigger.PollHttpConfig;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookConfig;
import com.app.common.model.trigger.WebhookDeliveryMode;
import com.app.crypto.util.EncryptionService;
import com.app.persistence.repository.TriggerRegistrationRepository;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowVersionRepository;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WebhookRegistrationServiceTest {

    @Mock
    private TriggerRegistrationRepository registrationRepository;
    @Mock
    private WorkflowDefinitionRepository definitionRepository;
    @Mock
    private WorkflowVersionRepository versionRepository;
    @Mock
    private EncryptionService encryptionService;
    @Mock
    private WebhookSubscribeLifecycle subscribeLifecycle;
    @Mock
    private WebhookCallbackTokens callbackTokens;

    private WebhookRegistrationService service;

    @BeforeEach
    void setUp() {
        service = new WebhookRegistrationService(
                registrationRepository,
                definitionRepository,
                versionRepository,
                new WorkflowVersionSnapshotMapper(),
                encryptionService,
                callbackTokens,
                subscribeLifecycle);
    }

    @Test
    void sync_generatesSigningSecretOnFirstSave() {
        when(encryptionService.encrypt(any())).thenAnswer(inv -> "enc_" + inv.getArgument(0));
        WorkflowDefinition definition = webhookDefinition("def-1", true);

        when(registrationRepository.findByWorkflowDefinitionId("def-1")).thenReturn(Optional.empty());
        when(registrationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.sync(definition);

        ArgumentCaptor<TriggerRegistration> captor = ArgumentCaptor.forClass(TriggerRegistration.class);
        verify(registrationRepository).save(captor.capture());
        TriggerRegistration saved = captor.getValue();

        assertEquals("def-1", saved.getWorkflowDefinitionId());
        assertEquals(TriggerRegistrationStatus.ACTIVE, saved.getStatus());
        assertNotNull(saved.getSigningSecret());
        assertEquals("enc_", saved.getSigningSecret().substring(0, 4));
    }

    @Test
    void sync_preservesExistingSigningSecretOnResync() {
        WorkflowDefinition definition = webhookDefinition("def-1", true);

        TriggerRegistration existing = TriggerRegistration.builder()
                .id("reg-1")
                .workflowDefinitionId("def-1")
                .triggerType(TriggerType.WEBHOOK)
                .signingSecret("enc_existing")
                .build();

        when(registrationRepository.findByWorkflowDefinitionId("def-1")).thenReturn(Optional.of(existing));
        when(registrationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.sync(definition);

        ArgumentCaptor<TriggerRegistration> captor = ArgumentCaptor.forClass(TriggerRegistration.class);
        verify(registrationRepository).save(captor.capture());
        TriggerRegistration saved = captor.getValue();

        assertEquals("enc_existing", saved.getSigningSecret());
        verify(encryptionService, never()).encrypt(any());
    }

    @Test
    void deactivate_setsDisabled() {
        TriggerRegistration registration = TriggerRegistration.builder()
                .id("reg-1")
                .workflowDefinitionId("def-1")
                .triggerType(TriggerType.WEBHOOK)
                .status(TriggerRegistrationStatus.ACTIVE)
                .build();

        when(registrationRepository.findByWorkflowDefinitionId("def-1")).thenReturn(Optional.of(registration));
        when(registrationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.deactivate("def-1");

        assertEquals(TriggerRegistrationStatus.DISABLED, registration.getStatus());
        verify(registrationRepository).save(registration);
    }

    @Test
    void sync_nonWebhookTriggerDeactivatesExistingWebhookRegistration() {
        WorkflowDefinition manual = new WorkflowDefinition();
        manual.setId("def-1");
        manual.setOrganizationId("org-1");
        manual.setStatus(WorkflowStatus.PUBLISHED);
        manual.setPublishedVersion(1);
        manual.setTrigger(TriggerConfig.builder().type(TriggerType.MANUAL).build());

        TriggerRegistration registration = TriggerRegistration.builder()
                .id("reg-1")
                .workflowDefinitionId("def-1")
                .triggerType(TriggerType.WEBHOOK)
                .status(TriggerRegistrationStatus.ACTIVE)
                .build();

        WorkflowVersion v1 = WorkflowVersion.builder()
                .organizationId("org-1")
                .workflowDefinitionId("def-1")
                .version(1)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .trigger(TriggerConfig.builder()
                        .type(TriggerType.WEBHOOK)
                        .webhook(WebhookConfig.builder()
                                .deliveryMode(WebhookDeliveryMode.SUBSCRIBE)
                                .active(true)
                                .unsubscribeHttp(PollHttpConfig.builder().url("https://v.example/unsub").build())
                                .build())
                        .build())
                .build();

        when(registrationRepository.findByWorkflowDefinitionId("def-1")).thenReturn(Optional.of(registration));
        when(definitionRepository.findById("def-1")).thenReturn(Optional.of(manual));
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-1", "def-1", 1))
                .thenReturn(Optional.of(v1));
        when(registrationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.sync(manual);

        verify(subscribeLifecycle).onDeactivate(registration);
        assertEquals(TriggerRegistrationStatus.DISABLED, registration.getStatus());
        assertNull(registration.getExternalSubscriptionId());
        assertNull(registration.getConfigFingerprint());
        verify(registrationRepository).save(registration);
    }

    @Test
    void deactivate_manualV2AlreadySavedAsPublished_scansPriorPublishedSubscribeSnapshotAndClearsState() {
        WorkflowDefinition draftManualV2 = new WorkflowDefinition();
        draftManualV2.setId("def-1");
        draftManualV2.setOrganizationId("org-1");
        draftManualV2.setStatus(WorkflowStatus.PUBLISHED);
        draftManualV2.setPublishedVersion(2);
        draftManualV2.setTrigger(TriggerConfig.builder().type(TriggerType.MANUAL).build());

        TriggerRegistration registration = TriggerRegistration.builder()
                .id("reg-1")
                .workflowDefinitionId("def-1")
                .triggerType(TriggerType.WEBHOOK)
                .status(TriggerRegistrationStatus.ACTIVE)
                .externalSubscriptionId("ext-sub-1")
                .configFingerprint("fp-old")
                .build();

        WorkflowVersion v2Manual = WorkflowVersion.builder()
                .organizationId("org-1")
                .workflowDefinitionId("def-1")
                .version(2)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .trigger(TriggerConfig.builder().type(TriggerType.MANUAL).build())
                .build();

        WorkflowVersion v1Subscribe = WorkflowVersion.builder()
                .organizationId("org-1")
                .workflowDefinitionId("def-1")
                .version(1)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .trigger(TriggerConfig.builder()
                        .type(TriggerType.WEBHOOK)
                        .webhook(WebhookConfig.builder()
                                .deliveryMode(WebhookDeliveryMode.SUBSCRIBE)
                                .active(true)
                                .unsubscribeHttp(PollHttpConfig.builder().url("https://v.example/unsub").build())
                                .build())
                        .build())
                .build();

        when(registrationRepository.findByWorkflowDefinitionId("def-1")).thenReturn(Optional.of(registration));
        when(definitionRepository.findById("def-1")).thenReturn(Optional.of(draftManualV2));
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-1", "def-1", 2))
                .thenReturn(Optional.of(v2Manual));
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndSnapshotTypeOrderByVersionDesc(
                eq("org-1"), eq("def-1"), eq(WorkflowVersionSnapshotType.PUBLISHED), eq(PageRequest.of(0, 20))))
                .thenReturn(new PageImpl<>(List.of(v2Manual, v1Subscribe)));
        when(registrationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.deactivate("def-1");

        verify(subscribeLifecycle).onDeactivate(registration);
        assertEquals(TriggerRegistrationStatus.DISABLED, registration.getStatus());
        assertNull(registration.getExternalSubscriptionId());
        assertNull(registration.getConfigFingerprint());
        verify(registrationRepository).save(registration);
    }

    @Test
    void sync_subscribeToPassiveWebhook_deactivatesSubscribeAndPreservesActiveStatus() {
        WorkflowDefinition passiveV2 = new WorkflowDefinition();
        passiveV2.setId("def-1");
        passiveV2.setOrganizationId("org-1");
        passiveV2.setStatus(WorkflowStatus.PUBLISHED);
        passiveV2.setPublishedVersion(2);
        passiveV2.setTrigger(TriggerConfig.builder()
                .type(TriggerType.WEBHOOK)
                .webhook(WebhookConfig.builder()
                        .deliveryMode(WebhookDeliveryMode.PASSIVE)
                        .active(true)
                        .build())
                .build());

        TriggerRegistration existing = TriggerRegistration.builder()
                .id("reg-1")
                .workflowDefinitionId("def-1")
                .triggerType(TriggerType.WEBHOOK)
                .status(TriggerRegistrationStatus.ACTIVE)
                .signingSecret("enc_secret")
                .externalSubscriptionId("ext-sub-2")
                .configFingerprint("fp-2")
                .build();

        when(registrationRepository.findByWorkflowDefinitionId("def-1")).thenReturn(Optional.of(existing));
        when(registrationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.sync(passiveV2);

        verify(subscribeLifecycle).onDeactivate(existing);
        verify(subscribeLifecycle, never()).onSync(any(), any());
        assertEquals(TriggerRegistrationStatus.ACTIVE, existing.getStatus());
        assertNull(existing.getExternalSubscriptionId());
        assertNull(existing.getConfigFingerprint());
    }

    @Test
    void sync_subscribeInactive_deactivatesSubscribeAndSetsPaused() {
        WorkflowDefinition inactiveSubscribe = new WorkflowDefinition();
        inactiveSubscribe.setId("def-1");
        inactiveSubscribe.setTrigger(TriggerConfig.builder()
                .type(TriggerType.WEBHOOK)
                .webhook(WebhookConfig.builder()
                        .deliveryMode(WebhookDeliveryMode.SUBSCRIBE)
                        .active(false)
                        .build())
                .build());

        TriggerRegistration existing = TriggerRegistration.builder()
                .id("reg-1")
                .workflowDefinitionId("def-1")
                .triggerType(TriggerType.WEBHOOK)
                .status(TriggerRegistrationStatus.ACTIVE)
                .signingSecret("enc_secret")
                .externalSubscriptionId("ext-sub-3")
                .configFingerprint("fp-3")
                .build();

        when(registrationRepository.findByWorkflowDefinitionId("def-1")).thenReturn(Optional.of(existing));
        when(registrationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.sync(inactiveSubscribe);

        verify(subscribeLifecycle).onDeactivate(existing);
        verify(subscribeLifecycle, never()).onSync(any(), any());
        assertEquals(TriggerRegistrationStatus.PAUSED, existing.getStatus());
    }

    @Test
    void deactivate_alreadyDisabledWithoutSubscriptionState_doesNotReinvokeUnsubscribe() {
        TriggerRegistration alreadyDisabled = TriggerRegistration.builder()
                .id("reg-1")
                .workflowDefinitionId("def-1")
                .triggerType(TriggerType.WEBHOOK)
                .status(TriggerRegistrationStatus.DISABLED)
                .build();

        when(registrationRepository.findByWorkflowDefinitionId("def-1")).thenReturn(Optional.of(alreadyDisabled));
        when(registrationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.deactivate("def-1");

        verify(subscribeLifecycle, never()).onDeactivate(any());
        verify(registrationRepository).save(alreadyDisabled);
    }

    private WorkflowDefinition webhookDefinition(String definitionId, boolean active) {
        WorkflowDefinition definition = new WorkflowDefinition();
        definition.setId(definitionId);
        definition.setTrigger(TriggerConfig.builder()
                .type(TriggerType.WEBHOOK)
                .webhook(WebhookConfig.builder().active(active).build())
                .build());
        return definition;
    }
}
