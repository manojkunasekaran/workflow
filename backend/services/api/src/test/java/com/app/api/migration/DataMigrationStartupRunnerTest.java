package com.app.api.migration;

import com.app.api.service.TriggerActivationService;
import com.app.api.service.form.FormRegistrationService;
import com.app.common.constant.CollectionNames;
import com.app.common.entity.Organization;
import com.app.common.entity.TriggerRegistration;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookConfig;
import com.app.persistence.config.PersistenceIndexConfiguration;
import com.app.persistence.config.properties.WorkflowPersistenceProperties;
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
import org.mockito.InOrder;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.IndexDefinition;
import org.springframework.data.mongodb.core.index.IndexField;
import org.springframework.data.mongodb.core.index.IndexInfo;
import org.springframework.data.mongodb.core.index.IndexOperations;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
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
    @Mock private MongoTemplate mongoTemplate;
    @Mock private IndexOperations versionIndexOps;
    @Mock private IndexOperations secondaryIndexOps;

    private DataMigrationStartupRunner runner;
    private com.app.api.config.AuthProperties authProperties;
    private com.app.api.config.properties.WorkflowApiProperties workflowApiProperties;
    @Mock private IndexOperations accountIndexOps;
    @Mock private IndexOperations memberIndexOps;
    @Mock private IndexOperations historyIndexOps;
    @Mock private org.springframework.beans.factory.ObjectProvider<com.app.persistence.service.SecureWorkflowPinVerifier> securePinVerifierProvider;
    @Mock private com.app.persistence.service.SecureWorkflowPinVerifier securePinVerifier;

    @BeforeEach
    void setUp() {
        authProperties = new com.app.api.config.AuthProperties();
        authProperties.setMode(com.app.common.auth.AuthMode.DEMO);
        workflowApiProperties = new com.app.api.config.properties.WorkflowApiProperties();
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
                oauthStateRepository, authProperties, workflowApiProperties, securePinVerifierProvider);
        lenient().when(securePinVerifierProvider.getIfAvailable()).thenReturn(securePinVerifier);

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
    void oauthStartupNeverSeedsDemoOrReassignsAccountsAndDoesNotMoveLegacyData() {
        authProperties.setMode(com.app.common.auth.AuthMode.OAUTH);
        runner.runMigrations();
        runner.runMigrations();
        verify(securePinVerifier, times(2)).verify();
        verify(workflowDefinitionRepository, never()).findAll();
        verifyNoInteractions(userAccountRepository, membershipRepository, credentialRepository,
                integrationRepository, executionRepository, authSessionRepository, triggerActivationService);
        verify(organizationRepository, never()).save(any());
        verify(workflowDefinitionRepository, never()).save(any());
    }

    @Test
    void oauthStartupRejectsLegacyUnpinnedWorkflowWithoutPublishingIt() {
        authProperties.setMode(com.app.common.auth.AuthMode.OAUTH);
        doThrow(new IllegalStateException("Workflow version authority is incomplete; reconcile before secure startup."))
                .when(securePinVerifier).verify();
        assertThatThrownBy(runner::runMigrations).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("reconcile before secure startup");
        verify(workflowDefinitionRepository, never()).save(any());
        verify(workflowVersionRepository, never()).insert(any(WorkflowVersion.class));
        verifyNoInteractions(userAccountRepository, membershipRepository, triggerActivationService);
    }

    @Test
    void oauthStartupFailsIfSecurePersistenceVerifierUnavailable() {
        authProperties.setMode(com.app.common.auth.AuthMode.OAUTH);
        when(securePinVerifierProvider.getIfAvailable()).thenReturn(null);
        assertThatThrownBy(runner::runMigrations).hasMessageContaining("persistence is required");
        verifyNoInteractions(securePinVerifier, userAccountRepository, membershipRepository);
        verify(organizationRepository, never()).save(any());
    }

    @Test
    void durableSourceModeNeverRunsLegacyStartupWriters() {
        workflowApiProperties.setSourceWriterMode(com.app.api.config.properties.WorkflowApiProperties.SourceWriterMode.DURABLE_REQUIRED);
        runner.runMigrations();
        verify(securePinVerifier).verify();
        verifyNoInteractions(organizationRepository, userAccountRepository, membershipRepository, triggerActivationService);
        verify(workflowDefinitionRepository, never()).save(any());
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
        AtomicReference<WorkflowVersion> persistedVersion = new AtomicReference<>();
        when(workflowVersionRepository.insert(any(WorkflowVersion.class))).thenAnswer(inv -> {
            WorkflowVersion snapshot = inv.getArgument(0);
            persistedVersion.set(snapshot);
            return snapshot;
        });
        when(workflowVersionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion(
                "platform-admin-org", "wf-legacy-active", 1))
                .thenAnswer(inv -> Optional.ofNullable(persistedVersion.get()));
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
        verify(workflowVersionRepository, times(1)).insert(verCaptor.capture());
        assertThat(verCaptor.getValue().getVersion()).isEqualTo(1);
        assertThat(verCaptor.getValue().getSnapshotType()).isEqualTo(WorkflowVersionSnapshotType.PUBLISHED);
        verify(triggerActivationService, times(1)).sync(any());
        InOrder writes = inOrder(workflowVersionRepository, triggerActivationService, workflowDefinitionRepository);
        writes.verify(workflowVersionRepository).insert(any(WorkflowVersion.class));
        writes.verify(triggerActivationService).sync(any());
        writes.verify(workflowDefinitionRepository).save(activeLegacy);

        // Second migration pass validates the immutable pointer without additional writes.
        runner.runMigrations();

        verify(workflowVersionRepository, times(1)).insert(any(WorkflowVersion.class));
        verify(triggerActivationService, times(1)).sync(any());
        verify(workflowDefinitionRepository, never()).save(ephemeralDraft);
    }

    @Test
    void snapshotInsertFailureLeavesLegacyUnpublishedAndRetrySucceeds() {
        WorkflowDefinition legacy = activeLegacy("wf-insert-failure");
        when(workflowDefinitionRepository.findAll()).thenReturn(List.of(legacy));
        when(workflowVersionRepository.insert(any(WorkflowVersion.class)))
                .thenThrow(new IllegalStateException("snapshot insert failed"))
                .thenAnswer(inv -> inv.getArgument(0));
        when(workflowDefinitionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        assertThatThrownBy(runner::runMigrations)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("snapshot insert failed");

        assertThat(legacy.getStatus()).isNull();
        assertThat(legacy.getPublishedVersion()).isNull();
        verify(workflowDefinitionRepository, never()).save(any());
        verify(triggerActivationService, never()).sync(any());

        runner.runMigrations();

        assertThat(legacy.getStatus()).isEqualTo(WorkflowStatus.PUBLISHED);
        assertThat(legacy.getPublishedVersion()).isEqualTo(1);

        verify(workflowVersionRepository, times(2)).insert(any(WorkflowVersion.class));
        verify(workflowDefinitionRepository).save(legacy);
        verify(triggerActivationService).sync(any());
    }

    @Test
    void publicationPointerWriteFailureResumesOriginalSnapshotWithoutDuplicatingHistory() {
        WorkflowDefinition legacy = activeLegacy("wf-pointer-failure");
        AtomicReference<WorkflowVersion> persistedVersion = new AtomicReference<>();
        when(workflowDefinitionRepository.findAll()).thenReturn(List.of(legacy));
        when(workflowVersionRepository.findTopByOrganizationIdAndWorkflowDefinitionIdOrderByVersionDesc(
                "platform-admin-org", legacy.getId()))
                .thenAnswer(inv -> Optional.ofNullable(persistedVersion.get()));
        when(workflowVersionRepository.insert(any(WorkflowVersion.class))).thenAnswer(inv -> {
            WorkflowVersion snapshot = inv.getArgument(0);
            persistedVersion.set(snapshot);
            return snapshot;
        });
        when(triggerRegistrationRepository.findByWorkflowDefinitionId(legacy.getId()))
                .thenReturn(Optional.empty(), Optional.of(TriggerRegistration.builder().build()));
        when(workflowDefinitionRepository.save(legacy))
                .thenAnswer(inv -> {
                    // The attempted write fails: next findAll returns the stored legacy state.
                    legacy.setStatus(null);
                    legacy.setPublishedVersion(null);
                    legacy.setDraftVersion(null);
                    throw new IllegalStateException("definition write failed");
                })
                .thenAnswer(inv -> inv.getArgument(0));

        assertThatThrownBy(runner::runMigrations)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("definition write failed");
        assertThat(legacy.getPublishedVersion()).isNull();
        String snapshotId = persistedVersion.get().getId();

        runner.runMigrations();

        assertThat(legacy.getStatus()).isEqualTo(WorkflowStatus.PUBLISHED);
        assertThat(legacy.getPublishedVersion()).isEqualTo(1);
        assertThat(persistedVersion.get().getId()).isEqualTo(snapshotId);
        verify(workflowVersionRepository, times(1)).insert(any(WorkflowVersion.class));
        verify(workflowDefinitionRepository, times(2)).save(legacy);
        verify(triggerActivationService, times(1)).sync(any());
    }

    @Test
    void triggerRegistrationFailureResumesSnapshotAndRetriesRegistrationBeforePublication() {
        WorkflowDefinition legacy = activeLegacy("wf-trigger-failure");
        WorkflowVersion existing = migratedSnapshot(legacy);
        when(workflowDefinitionRepository.findAll()).thenReturn(List.of(legacy));
        when(workflowVersionRepository.findTopByOrganizationIdAndWorkflowDefinitionIdOrderByVersionDesc(
                "platform-admin-org", legacy.getId())).thenReturn(Optional.of(existing));
        doThrow(new IllegalStateException("trigger registration failed"))
                .doNothing().when(triggerActivationService).sync(any());
        when(workflowDefinitionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        assertThatThrownBy(runner::runMigrations)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("trigger registration failed");
        assertThat(legacy.getStatus()).isNull();
        assertThat(legacy.getPublishedVersion()).isNull();
        verify(workflowDefinitionRepository, never()).save(any());

        runner.runMigrations();

        assertThat(legacy.getStatus()).isEqualTo(WorkflowStatus.PUBLISHED);
        assertThat(legacy.getPublishedVersion()).isEqualTo(1);
        verify(workflowVersionRepository, never()).insert(any(WorkflowVersion.class));
        verify(triggerActivationService, times(2)).sync(any());
    }

    @Test
    void existingPublishedVersionWithMissingSnapshotFailsClosedWithoutInventingHistory() {
        WorkflowDefinition legacy = activeLegacy("wf-missing-snapshot");
        legacy.setStatus(WorkflowStatus.PUBLISHED);
        legacy.setPublishedVersion(1);
        legacy.setDraftVersion(1);
        when(workflowDefinitionRepository.findAll()).thenReturn(List.of(legacy));

        assertThatThrownBy(runner::runMigrations)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Published snapshot is absent or invalid");

        verify(workflowVersionRepository, never()).insert(any(WorkflowVersion.class));
        verify(workflowDefinitionRepository, never()).save(any());
        verify(triggerActivationService, never()).sync(any());
    }

    @Test
    void nonPublishedSnapshotCannotSatisfyPublishedPointer() {
        WorkflowDefinition workflow = activeLegacy("wf-invalid-snapshot-type");
        workflow.setStatus(WorkflowStatus.PUBLISHED);
        workflow.setPublishedVersion(1);
        WorkflowVersion wrongType = migratedSnapshot(workflow);
        wrongType.setSnapshotType(WorkflowVersionSnapshotType.PRE_RESTORE_BACKUP);

        when(workflowDefinitionRepository.findAll()).thenReturn(List.of(workflow));
        when(workflowVersionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion(
                "platform-admin-org", workflow.getId(), 1)).thenReturn(Optional.of(wrongType));

        assertThatThrownBy(runner::runMigrations)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Published snapshot is absent or invalid");
        verify(workflowVersionRepository, never()).insert(any(WorkflowVersion.class));
        verify(workflowDefinitionRepository, never()).save(any());
    }

    @Test
    void validExistingPublishedVersionAndDraftArePreserved() {
        WorkflowDefinition published = activeLegacy("wf-current-version");
        published.setStatus(WorkflowStatus.PUBLISHED);
        published.setPublishedVersion(3);
        published.setDraftVersion(7);
        published.setHasUnpublishedChanges(true);
        WorkflowVersion version = WorkflowVersion.builder()
                .id("snapshot-v3")
                .organizationId("platform-admin-org")
                .workflowDefinitionId(published.getId())
                .version(3)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .name("Original published name")
                .build();

        WorkflowDefinition draft = activeLegacy("wf-current-draft");
        draft.setStatus(WorkflowStatus.DRAFT);
        draft.setDraftVersion(4);

        when(workflowDefinitionRepository.findAll()).thenReturn(List.of(published, draft));
        when(workflowVersionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion(
                "platform-admin-org", published.getId(), 3)).thenReturn(Optional.of(version));

        runner.runMigrations();

        assertThat(published.getDraftVersion()).isEqualTo(7);
        assertThat(published.getPublishedVersion()).isEqualTo(3);
        assertThat(published.isHasUnpublishedChanges()).isTrue();
        assertThat(published.getName()).isEqualTo("Legacy webhook");
        assertThat(draft.getStatus()).isEqualTo(WorkflowStatus.DRAFT);
        assertThat(draft.getDraftVersion()).isEqualTo(4);
        verify(workflowVersionRepository, never()).insert(any(WorkflowVersion.class));
        verify(workflowDefinitionRepository, never()).save(any());
        verify(triggerActivationService, never()).sync(any());
    }

    @Test
    void unknownVersionHistoryMustNotBeRepublishedOrOverwritten() {
        WorkflowDefinition legacy = activeLegacy("wf-unknown-history");
        WorkflowVersion existing = migratedSnapshot(legacy);
        existing.setPublishedBy("user-id");
        when(workflowDefinitionRepository.findAll()).thenReturn(List.of(legacy));
        when(workflowVersionRepository.findTopByOrganizationIdAndWorkflowDefinitionIdOrderByVersionDesc(
                "platform-admin-org", legacy.getId())).thenReturn(Optional.of(existing));

        assertThatThrownBy(runner::runMigrations)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("unexpected version history");

        verify(workflowVersionRepository, never()).insert(any(WorkflowVersion.class));
        verify(workflowDefinitionRepository, never()).save(any());
        verify(triggerActivationService, never()).sync(any());
    }

    @Test
    void modifiedLegacyDraftCannotBeSilentlyRepublishedOverMigrationSnapshot() {
        WorkflowDefinition legacy = activeLegacy("wf-changed-legacy");
        WorkflowVersion existing = migratedSnapshot(legacy);
        legacy.setName("Changed since snapshot");
        when(workflowDefinitionRepository.findAll()).thenReturn(List.of(legacy));
        when(workflowVersionRepository.findTopByOrganizationIdAndWorkflowDefinitionIdOrderByVersionDesc(
                "platform-admin-org", legacy.getId())).thenReturn(Optional.of(existing));

        assertThatThrownBy(runner::runMigrations)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Legacy definition changed since the migration snapshot");

        assertThat(legacy.getStatus()).isNull();
        verify(workflowVersionRepository, never()).insert(any(WorkflowVersion.class));
        verify(workflowDefinitionRepository, never()).save(any());
        verify(triggerActivationService, never()).sync(any());
    }

    @Test
    void applicationReadyCreatesAndVerifiesRequiredIndexBeforeMigrationInserts() {
        WorkflowDefinition legacy = activeLegacy("wf-index-order");
        when(workflowDefinitionRepository.findAll()).thenReturn(List.of(legacy));
        when(workflowVersionRepository.insert(any(WorkflowVersion.class))).thenAnswer(inv -> inv.getArgument(0));
        when(workflowDefinitionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(mongoTemplate.indexOps(CollectionNames.WORKFLOW_VERSIONS)).thenReturn(versionIndexOps);
        when(mongoTemplate.indexOps(CollectionNames.USER_ACCOUNTS)).thenReturn(accountIndexOps);
        when(accountIndexOps.getIndexInfo()).thenReturn(List.of(new IndexInfo(List.of(
                IndexField.create("signInMethod", Sort.Direction.ASC), IndexField.create("providerUserId", Sort.Direction.ASC)),
                "auth_provider_identity_unique", true, false, null)));
        when(mongoTemplate.indexOps(CollectionNames.ORGANIZATION_MEMBERSHIPS)).thenReturn(memberIndexOps);
        when(memberIndexOps.getIndexInfo()).thenReturn(List.of(new IndexInfo(List.of(
                IndexField.create("userId", Sort.Direction.ASC), IndexField.create("organizationId", Sort.Direction.ASC)),
                "manual_admission_member_org_unique", true, false, null)));
        when(mongoTemplate.indexOps(CollectionNames.WORKFLOW_EXECUTIONS)).thenReturn(historyIndexOps);
        when(historyIndexOps.getIndexInfo()).thenReturn(List.of(new IndexInfo(List.of(
                IndexField.create("organizationId", Sort.Direction.ASC), IndexField.create("targetTaskId", Sort.Direction.ASC),
                IndexField.create("startTime", Sort.Direction.DESC), IndexField.create("_id", Sort.Direction.DESC)),
                "execution_history_org_root_start_id", false, false, null)));
        when(mongoTemplate.indexOps(CollectionNames.WORKFLOW_AUDIT_LOGS)).thenReturn(secondaryIndexOps);
        when(mongoTemplate.indexOps(CollectionNames.TRIGGER_MCP_LOGS)).thenReturn(secondaryIndexOps);
        when(versionIndexOps.getIndexInfo()).thenReturn(List.of(new IndexInfo(List.of(
                IndexField.create("organizationId", Sort.Direction.ASC),
                IndexField.create("workflowDefinitionId", Sort.Direction.ASC),
                IndexField.create("version", Sort.Direction.ASC)),
                "org_workflow_version_unique", true, false, null)));

        try (AnnotationConfigApplicationContext context = startupListenerContext()) {
            publishReady(context);
        }

        InOrder order = inOrder(versionIndexOps, workflowVersionRepository);
        order.verify(versionIndexOps).ensureIndex(any(IndexDefinition.class));
        order.verify(versionIndexOps).getIndexInfo();
        order.verify(workflowVersionRepository).insert(any(WorkflowVersion.class));
        assertThat(legacy.getStatus()).isEqualTo(WorkflowStatus.PUBLISHED);
    }

    @Test
    void applicationReadyIndexConflictPreventsMigration() {
        when(mongoTemplate.indexOps(CollectionNames.WORKFLOW_VERSIONS)).thenReturn(versionIndexOps);
        when(versionIndexOps.ensureIndex(any(IndexDefinition.class)))
                .thenThrow(new IllegalStateException("Required index conflict"));

        try (AnnotationConfigApplicationContext context = startupListenerContext()) {
            assertThatThrownBy(() -> publishReady(context))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Required index conflict");
        }

        verifyNoInteractions(workflowDefinitionRepository, workflowVersionRepository);
    }

    private AnnotationConfigApplicationContext startupListenerContext() {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.registerBean(MongoTemplate.class, () -> mongoTemplate);
        context.register(WorkflowPersistenceProperties.class, PersistenceIndexConfiguration.class);
        context.registerBean(DataMigrationStartupRunner.class, () -> runner);
        context.refresh();
        return context;
    }

    private void publishReady(AnnotationConfigApplicationContext context) {
        context.publishEvent(new ApplicationReadyEvent(new SpringApplication(DataMigrationStartupRunner.class),
                new String[0], context, Duration.ZERO));
    }

    private WorkflowDefinition activeLegacy(String id) {
        return WorkflowDefinition.builder()
                .id(id)
                .organizationId("platform-admin-org")
                .name("Legacy webhook")
                .trigger(TriggerConfig.builder()
                        .type(TriggerType.WEBHOOK)
                        .webhook(WebhookConfig.builder().active(true).build())
                        .build())
                .build();
    }

    private WorkflowVersion migratedSnapshot(WorkflowDefinition definition) {
        WorkflowVersion snapshot = new WorkflowVersionSnapshotMapper().toSnapshot(
                definition, 1, WorkflowVersionSnapshotType.PUBLISHED,
                null, null, "Migrated legacy workflow", null);
        snapshot.setId("migration-snapshot");
        return snapshot;
    }
}
