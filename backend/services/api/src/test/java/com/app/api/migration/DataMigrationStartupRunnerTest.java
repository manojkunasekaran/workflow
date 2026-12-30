package com.app.api.migration;

import com.app.api.service.TriggerActivationService;
import com.app.api.service.form.FormRegistrationService;
import com.app.common.entity.Organization;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookConfig;
import com.app.persistence.repository.AuthSessionRepository;
import com.app.persistence.repository.ConnectorManifestRepository;
import com.app.persistence.repository.FormRegistrationRepository;
import com.app.persistence.repository.FormSubmissionRepository;
import com.app.persistence.repository.IntegrationCredentialRepository;
import com.app.persistence.repository.IntegrationRepository;
import com.app.persistence.repository.OAuthStateRepository;
import com.app.persistence.repository.OrganizationMembershipRepository;
import com.app.persistence.repository.OrganizationRepository;
import com.app.persistence.repository.TriggerRegistrationRepository;
import com.app.persistence.repository.UserAccountRepository;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowExecutionRepository;
import com.app.persistence.repository.WorkflowVersionRepository;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.HashMap;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DataMigrationStartupRunnerTest {

    @Mock private OrganizationRepository organizationRepository;
    @Mock private OrganizationMembershipRepository membershipRepository;
    @Mock private UserAccountRepository userAccountRepository;
    @Mock private WorkflowDefinitionRepository workflowDefinitionRepository;
    @Mock private WorkflowVersionRepository workflowVersionRepository;
    @Mock private TriggerRegistrationRepository triggerRegistrationRepository;
    @Mock private TriggerActivationService triggerActivationService;
    @Mock private FormRegistrationService formRegistrationService;
    @Mock private IntegrationCredentialRepository credentialRepository;
    @Mock private WorkflowExecutionRepository executionRepository;
    @Mock private IntegrationRepository integrationRepository;
    @Mock private FormRegistrationRepository formRegistrationRepository;
    @Mock private FormSubmissionRepository formSubmissionRepository;
    @Mock private ConnectorManifestRepository connectorManifestRepository;
    @Mock private AuthSessionRepository authSessionRepository;
    @Mock private OAuthStateRepository oauthStateRepository;

    private DataMigrationStartupRunner runner;

    @BeforeEach
    void setUp() {
        runner = new DataMigrationStartupRunner(
                organizationRepository,
                membershipRepository,
                userAccountRepository,
                workflowDefinitionRepository,
                workflowVersionRepository,
                new WorkflowVersionSnapshotMapper(),
                triggerRegistrationRepository,
                triggerActivationService,
                formRegistrationService,
                credentialRepository,
                executionRepository,
                integrationRepository,
                formRegistrationRepository,
                formSubmissionRepository,
                connectorManifestRepository,
                authSessionRepository,
                oauthStateRepository);

        lenient().when(organizationRepository.existsById("default-org")).thenReturn(false);
        lenient().when(organizationRepository.existsById("platform-admin-org")).thenReturn(true);
        lenient().when(organizationRepository.existsById("demo-org")).thenReturn(true);
        Organization adminOrg = new Organization();
        adminOrg.setId("platform-admin-org");
        adminOrg.setSettings(new HashMap<>());
        lenient().when(organizationRepository.findAll()).thenReturn(List.of(adminOrg));
        lenient().when(userAccountRepository.findBySignInMethodAndProviderUserId(any(), any()))
                .thenReturn(Optional.empty());
        lenient().when(membershipRepository.findByUserId(any())).thenReturn(List.of());
        lenient().when(membershipRepository.findByUserIdAndOrganizationId(any(), any()))
                .thenReturn(Optional.empty());
    }

    @Test
    void migrateLegacyWorkflowVersioning_migratesActiveToPublishedAndInactiveToDraftIdempotently() {
        WorkflowDefinition activeLegacy = WorkflowDefinition.builder()
                .id("wf-legacy-active")
                .organizationId("platform-admin-org")
                .name("Active Webhook")
                .trigger(TriggerConfig.builder()
                        .type(TriggerType.WEBHOOK)
                        .webhook(WebhookConfig.builder().active(true).build())
                        .build())
                .build();

        WorkflowDefinition inactiveLegacy = WorkflowDefinition.builder()
                .id("wf-legacy-draft")
                .organizationId("platform-admin-org")
                .name("Manual Legacy")
                .trigger(TriggerConfig.builder().type(TriggerType.MANUAL).build())
                .build();

        WorkflowDefinition ephemeralDraft = WorkflowDefinition.builder()
                .id("draft_tmp_1")
                .organizationId("platform-admin-org")
                .name("Ephemeral")
                .build();

        when(workflowDefinitionRepository.findAll())
                .thenReturn(List.of(activeLegacy, inactiveLegacy, ephemeralDraft));
        when(workflowDefinitionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(workflowVersionRepository.existsByOrganizationIdAndWorkflowDefinitionId("platform-admin-org", "wf-legacy-active"))
                .thenReturn(false);
        when(workflowVersionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(triggerRegistrationRepository.findByWorkflowDefinitionId("wf-legacy-active"))
                .thenReturn(Optional.empty());

        // First migration pass
        runner.runMigrations();

        assertThat(activeLegacy.getStatus()).isEqualTo(WorkflowStatus.PUBLISHED);
        assertThat(activeLegacy.getPublishedVersion()).isEqualTo(1);
        assertThat(activeLegacy.getDraftVersion()).isEqualTo(1);
        assertThat(activeLegacy.isHasUnpublishedChanges()).isFalse();

        assertThat(inactiveLegacy.getStatus()).isEqualTo(WorkflowStatus.DRAFT);
        assertThat(inactiveLegacy.getPublishedVersion()).isNull();
        assertThat(inactiveLegacy.getDraftVersion()).isEqualTo(1);
        assertThat(inactiveLegacy.isHasUnpublishedChanges()).isTrue();

        ArgumentCaptor<WorkflowVersion> verCaptor = ArgumentCaptor.forClass(WorkflowVersion.class);
        verify(workflowVersionRepository, times(1)).save(verCaptor.capture());
        assertThat(verCaptor.getValue().getVersion()).isEqualTo(1);
        assertThat(verCaptor.getValue().getSnapshotType()).isEqualTo(WorkflowVersionSnapshotType.PUBLISHED);
        verify(triggerActivationService, times(1)).sync(any());

        // Second migration pass must be completely idempotent (status != null skipped)
        runner.runMigrations();

        verify(workflowVersionRepository, times(1)).save(any());
        verify(triggerActivationService, times(1)).sync(any());
        verify(workflowDefinitionRepository, never()).save(ephemeralDraft);
    }
}
