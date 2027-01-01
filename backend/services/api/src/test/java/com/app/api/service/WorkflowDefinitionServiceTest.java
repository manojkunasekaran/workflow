package com.app.api.service;

import com.app.api.dto.PublishWorkflowRequest;
import com.app.api.dto.PublishWorkflowResponse;
import com.app.api.dto.RestoreWorkflowVersionRequest;
import com.app.api.dto.RestoreWorkflowVersionResponse;
import com.app.api.dto.TestNodeRequest;
import com.app.api.dto.WorkflowDefinitionResponse;
import com.app.api.dto.WorkflowDtoMapper;
import com.app.api.service.form.FormRegistrationService;
import com.app.api.service.organization.OrganizationAccess;
import com.app.api.service.webhook.WebhookOpenModeGuard;
import com.app.api.validation.WorkflowDefinitionValidator;
import com.app.common.constant.WorkflowExecutionStatus;
import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.exception.WorkflowSourceWriterUnavailableException;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowExecution;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.exception.ValidationException;
import com.app.common.model.task.TaskType;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.trigger.PollConfig;
import com.app.common.model.trigger.PollHttpConfig;
import com.app.common.model.trigger.PollScheduleConfig;
import com.app.common.model.trigger.PollScheduleMode;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookConfig;
import com.app.common.model.trigger.WebhookInboundConfig;
import com.app.common.model.trigger.WebhookVerificationMode;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowExecutionRepository;
import com.app.persistence.repository.WorkflowVersionRepository;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WorkflowDefinitionServiceTest {

    private static final String ORG_ID = "platform-admin-org";

    @Mock
    private WorkflowDefinitionRepository repository;

    @Mock
    private WorkflowVersionRepository versionRepository;

    @Spy
    private WorkflowVersionSnapshotMapper snapshotMapper = new WorkflowVersionSnapshotMapper();

    @Mock
    private WorkflowDefinitionValidator validator;

    @Mock
    private TriggerActivationService triggerActivationService;

    @Mock
    private WorkflowExecutionService executionService;

    @Mock
    private WorkflowExecutionRepository executionRepository;

    @Mock
    private OrganizationAccess organizationAccess;

    @Mock
    private FormRegistrationService formRegistrationService;

    @Mock
    private WebhookOpenModeGuard webhookOpenModeGuard;

    @Mock
    private WorkflowAuditService workflowAuditService;

    private WorkflowDefinitionService service;
    private final WorkflowApiProperties sourceProperties = new WorkflowApiProperties();
    private WorkflowDefinition pollWorkflow;

    @BeforeEach
    void setUp() {
        lenient().when(organizationAccess.requireOrganizationId()).thenReturn(ORG_ID);
        lenient().when(workflowAuditService.resolveCurrentActor())
                .thenReturn(new WorkflowAuditService.ActorInfo("user-1", "admin@example.com"));
        service = new WorkflowDefinitionService(
                repository,
                versionRepository,
                snapshotMapper,
                validator,
                triggerActivationService,
                executionService,
                executionRepository,
                organizationAccess,
                formRegistrationService,
                webhookOpenModeGuard,
                workflowAuditService, new WorkflowSourceWriteGuard(sourceProperties));
        pollWorkflow = buildPollWorkflow("def-1");
        pollWorkflow.setOrganizationId(ORG_ID);
        pollWorkflow.setDraftVersion(1);
        pollWorkflow.setStatus(WorkflowStatus.DRAFT);
        pollWorkflow.setHasUnpublishedChanges(true);
    }

    @Test
    void durableRequiredBlocksAllLegacyDraftPublicationRestoreDeleteAndTestBeforeEffects() {
        sourceProperties.setSourceWriterMode(WorkflowApiProperties.SourceWriterMode.DURABLE_REQUIRED);
        WorkflowDefinition definition = new WorkflowDefinition();
        assertThrows(WorkflowSourceWriterUnavailableException.class, () -> service.createWorkflowDefinition(definition));
        assertThrows(WorkflowSourceWriterUnavailableException.class, () -> service.updateWorkflowDefinition("wf", definition));
        assertThrows(WorkflowSourceWriterUnavailableException.class, () -> service.publishWorkflow("wf", null));
        assertThrows(WorkflowSourceWriterUnavailableException.class, () -> service.unpublishWorkflow("wf", null));
        assertThrows(WorkflowSourceWriterUnavailableException.class, () -> service.restoreVersion("wf", 1, null));
        assertThrows(WorkflowSourceWriterUnavailableException.class, () -> service.deleteWorkflowDefinition("wf"));
        assertThrows(WorkflowSourceWriterUnavailableException.class, () -> service.testNode(null));
        verifyNoInteractions(repository, versionRepository, validator, triggerActivationService, executionService,
                formRegistrationService, workflowAuditService);
    }

    @Test
    void createWorkflowDefinition_initializesDraftAndSyncsTestFormOnly() {
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        doAnswer(invocation -> {
            WorkflowDefinition arg = invocation.getArgument(0);
            assertThat(arg.getId()).isNotBlank();
            assertThat(arg.getOrganizationId()).isEqualTo(ORG_ID);
            return null;
        }).when(validator).validate(any());

        WorkflowDefinition saved = service.createWorkflowDefinition(buildPollWorkflow("victim-id"));

        assertThat(saved.getId()).isNotEqualTo("victim-id");
        assertThat(saved.getOrganizationId()).isEqualTo(ORG_ID);
        assertThat(saved.getDraftVersion()).isEqualTo(1);
        assertThat(saved.getPublishedVersion()).isNull();
        assertThat(saved.getStatus()).isEqualTo(WorkflowStatus.DRAFT);
        assertThat(saved.isHasUnpublishedChanges()).isTrue();
        verify(formRegistrationService).syncTestFromWorkflowDefinition(saved);
        verify(formRegistrationService, never()).syncProdFromWorkflowDefinition(any());
        verify(triggerActivationService, never()).sync(any());
        verify(workflowAuditService).recordCreated(saved);
    }

    @Test
    void updateWorkflowDefinition_incrementsDraftSyncsTestFormOnlyAndAudits() {
        when(repository.findByIdAndOrganizationId("def-1", ORG_ID)).thenReturn(Optional.of(pollWorkflow));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkflowDefinition updated = buildPollWorkflow("def-1");
        updated.setName("Updated name");

        WorkflowDefinition saved = service.updateWorkflowDefinition("def-1", updated);

        assertThat(saved.getId()).isEqualTo("def-1");
        assertThat(saved.getName()).isEqualTo("Updated name");
        assertThat(saved.getDraftVersion()).isEqualTo(2);
        assertThat(saved.isHasUnpublishedChanges()).isTrue();
        verify(triggerActivationService, never()).deactivate(any());
        verify(triggerActivationService, never()).sync(any());
        verify(formRegistrationService).syncTestFromWorkflowDefinition(saved);
        verify(workflowAuditService).recordDraftUpdated(any(), eq(saved));
    }

    @Test
    void updateWorkflowDefinition_preservesMaskedWebhookSecretAndSensitiveHeaders() {
        WorkflowDefinition existing = buildWebhookAndPollSecretWorkflow("def-wh");
        when(repository.findByIdAndOrganizationId("def-wh", ORG_ID)).thenReturn(Optional.of(existing));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkflowDefinition incoming = buildWebhookAndPollSecretWorkflow("def-wh");
        incoming.getTrigger().getWebhook().getInbound().setSecret(WorkflowDtoMapper.MASKED_SECRET);
        incoming.getTrigger().getWebhook().getSubscribeHttp().setHeaders(
                new LinkedHashMap<>(Map.of("Authorization", WorkflowDtoMapper.MASKED_SECRET, "X-Custom", "plain")));

        WorkflowDefinition saved = service.updateWorkflowDefinition("def-wh", incoming, true);

        assertThat(saved.getTrigger().getWebhook().getInbound().getSecret()).isEqualTo("real-inbound-secret");
        assertThat(saved.getTrigger().getWebhook().getSubscribeHttp().getHeaders())
                .containsEntry("Authorization", "Bearer real-sub-token")
                .containsEntry("X-Custom", "plain");
    }

    @Test
    void updateWorkflowDefinition_clearsWebhookSecretWhenHasInboundSecretFalse() {
        WorkflowDefinition existing = buildWebhookAndPollSecretWorkflow("def-wh");
        when(repository.findByIdAndOrganizationId("def-wh", ORG_ID)).thenReturn(Optional.of(existing));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkflowDefinition incoming = buildWebhookAndPollSecretWorkflow("def-wh");
        incoming.getTrigger().getWebhook().getInbound().setSecret(null);

        WorkflowDefinition saved = service.updateWorkflowDefinition("def-wh", incoming, false);

        assertThat(saved.getTrigger().getWebhook().getInbound().getSecret()).isNull();
    }

    @Test
    void createWorkflowDefinition_failedTestFormSync_deletesOnlyOwnOrganizationRecord() {
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        doThrow(new IllegalStateException("slug collision"))
                .when(formRegistrationService).syncTestFromWorkflowDefinition(any());

        assertThrows(IllegalStateException.class,
                () -> service.createWorkflowDefinition(buildPollWorkflow("victim-id")));

        verify(repository, never()).deleteById(any());
        verify(repository).findByIdAndOrganizationId(any(), eq(ORG_ID));
        verify(workflowAuditService, never()).recordCreated(any());
    }

    @Test
    void publishWorkflow_createsImmutableVersionSyncsLiveTriggersAndAudits() {
        when(repository.findByIdAndOrganizationId("def-1", ORG_ID)).thenReturn(Optional.of(pollWorkflow));
        when(versionRepository.findTopByOrganizationIdAndWorkflowDefinitionIdOrderByVersionDesc(ORG_ID, "def-1"))
                .thenReturn(Optional.empty());
        when(versionRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        PublishWorkflowResponse response = service.publishWorkflow("def-1",
                PublishWorkflowRequest.builder().changeNote("  Initial release  ").build());

        assertThat(response.getWorkflow().getStatus()).isEqualTo(WorkflowStatus.PUBLISHED);
        assertThat(response.getWorkflow().getPublishedVersion()).isEqualTo(1);
        assertThat(response.getWorkflow().isHasUnpublishedChanges()).isFalse();
        assertThat(response.getVersion().getVersion()).isEqualTo(1);
        assertThat(response.getVersion().getChangeNote()).isEqualTo("Initial release");
        assertThat(response.getVersion().getTrigger().getPoll().getHttp().getHeaders().get("Authorization"))
                .isEqualTo(WorkflowDtoMapper.MASKED_SECRET);

        verify(triggerActivationService).sync(any());
        verify(formRegistrationService).syncProdFromWorkflowDefinition(any());
        verify(formRegistrationService).syncTestFromWorkflowDefinition(any());
        verify(workflowAuditService).recordPublished(any(), any(), eq("Initial release"));
    }

    @Test
    void publishWorkflow_retriesOnDuplicateKeyException() {
        when(repository.findByIdAndOrganizationId("def-1", ORG_ID)).thenReturn(Optional.of(pollWorkflow));
        when(versionRepository.findTopByOrganizationIdAndWorkflowDefinitionIdOrderByVersionDesc(ORG_ID, "def-1"))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(WorkflowVersion.builder().version(1).build()));
        when(versionRepository.save(any()))
                .thenThrow(new DuplicateKeyException("duplicate version 1"))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        PublishWorkflowResponse response = service.publishWorkflow("def-1", new PublishWorkflowRequest());

        assertThat(response.getVersion().getVersion()).isEqualTo(2);
        verify(versionRepository, times(2)).save(any());
    }

    @Test
    void unpublishWorkflow_deactivatesLiveTriggersPreservesTestAndAudits() {
        pollWorkflow.setStatus(WorkflowStatus.PUBLISHED);
        pollWorkflow.setPublishedVersion(3);
        pollWorkflow.setHasUnpublishedChanges(false);
        when(repository.findByIdAndOrganizationId("def-1", ORG_ID)).thenReturn(Optional.of(pollWorkflow));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkflowDefinitionResponse response = service.unpublishWorkflow("def-1",
                com.app.api.dto.UnpublishWorkflowRequest.builder().note("Pause").build());

        assertThat(response.getStatus()).isEqualTo(WorkflowStatus.DRAFT);
        assertThat(response.getPublishedVersion()).isNull();
        assertThat(response.isHasUnpublishedChanges()).isTrue();
        verify(triggerActivationService).deactivate("def-1");
        verify(formRegistrationService).deactivateProd("def-1");
        verify(formRegistrationService, never()).deleteForWorkflowDefinition(any());
        verify(workflowAuditService).recordUnpublished(any(), eq(3), eq("Pause"));
    }

    @Test
    void restoreVersion_dirtyDraftToDraft_createsBackupAndPreservesPublishedVersion() {
        pollWorkflow.setName("Dirty WIP");
        pollWorkflow.setStatus(WorkflowStatus.PUBLISHED);
        pollWorkflow.setPublishedVersion(2);
        pollWorkflow.setDraftVersion(3);
        pollWorkflow.setHasUnpublishedChanges(true);

        WorkflowVersion v1 = WorkflowVersion.builder()
                .id("ver-1")
                .organizationId(ORG_ID)
                .workflowDefinitionId("def-1")
                .version(1)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .name("Original v1")
                .tasks(pollWorkflow.getTasks())
                .trigger(pollWorkflow.getTrigger())
                .publishedAt(Instant.now())
                .build();

        when(repository.findByIdAndOrganizationId("def-1", ORG_ID)).thenReturn(Optional.of(pollWorkflow));
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion(ORG_ID, "def-1", 1))
                .thenReturn(Optional.of(v1));
        when(versionRepository.findTopByOrganizationIdAndWorkflowDefinitionIdOrderByVersionDesc(ORG_ID, "def-1"))
                .thenReturn(Optional.of(WorkflowVersion.builder().version(2).build()));
        when(versionRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        RestoreWorkflowVersionResponse response = service.restoreVersion("def-1", 1,
                RestoreWorkflowVersionRequest.builder().publish(false).changeNote("Stage v1").build());

        assertThat(response.isPublished()).isFalse();
        assertThat(response.getRestoredFromVersion()).isEqualTo(1);
        assertThat(response.getBackupVersion()).isNotNull();
        assertThat(response.getBackupVersion().getSnapshotType()).isEqualTo(WorkflowVersionSnapshotType.PRE_RESTORE_BACKUP);
        assertThat(response.getBackupVersion().getVersion()).isEqualTo(3);
        assertThat(response.getWorkflow().getName()).isEqualTo("Original v1");
        assertThat(response.getWorkflow().getStatus()).isEqualTo(WorkflowStatus.PUBLISHED);
        assertThat(response.getWorkflow().getPublishedVersion()).isEqualTo(2);
        assertThat(response.getWorkflow().getDraftVersion()).isEqualTo(4);
        assertThat(response.getWorkflow().isHasUnpublishedChanges()).isTrue();
        verify(triggerActivationService, never()).sync(any());
        verify(formRegistrationService).syncTestFromWorkflowDefinition(any());
        verify(workflowAuditService).recordVersionRestored(any(), any(), eq(1), eq(false), eq("Stage v1"));
        verify(workflowAuditService, never()).recordPublished(any(), any(), any());
    }

    @Test
    void restoreVersion_withPublishAndCleanDraft_skipsBackupAndPublishesImmediately() {
        pollWorkflow.setStatus(WorkflowStatus.PUBLISHED);
        pollWorkflow.setPublishedVersion(2);
        pollWorkflow.setDraftVersion(2);
        pollWorkflow.setHasUnpublishedChanges(false);

        WorkflowVersion v1 = WorkflowVersion.builder()
                .id("ver-1")
                .organizationId(ORG_ID)
                .workflowDefinitionId("def-1")
                .version(1)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .name("Original v1")
                .tasks(pollWorkflow.getTasks())
                .trigger(pollWorkflow.getTrigger())
                .publishedAt(Instant.now())
                .build();

        when(repository.findByIdAndOrganizationId("def-1", ORG_ID)).thenReturn(Optional.of(pollWorkflow));
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion(ORG_ID, "def-1", 1))
                .thenReturn(Optional.of(v1));
        when(versionRepository.findTopByOrganizationIdAndWorkflowDefinitionIdOrderByVersionDesc(ORG_ID, "def-1"))
                .thenReturn(Optional.of(WorkflowVersion.builder().version(2).build()));
        when(versionRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        RestoreWorkflowVersionResponse response = service.restoreVersion("def-1", 1,
                RestoreWorkflowVersionRequest.builder().publish(true).changeNote("Rollback").build());

        assertThat(response.isPublished()).isTrue();
        assertThat(response.getBackupVersion()).isNull();
        assertThat(response.getPublishedVersion().getVersion()).isEqualTo(3);
        assertThat(response.getPublishedVersion().getRestoredFromVersion()).isEqualTo(1);
        assertThat(response.getWorkflow().getPublishedVersion()).isEqualTo(3);
        assertThat(response.getWorkflow().isHasUnpublishedChanges()).isFalse();

        InOrder order = inOrder(workflowAuditService);
        order.verify(workflowAuditService).recordVersionRestored(any(), any(), eq(1), eq(true), eq("Rollback"));
        order.verify(workflowAuditService).recordPublished(any(), any(), eq("Rollback"));
    }

    @Test
    void restoreVersion_invalidTargetSnapshot_rejectsBeforeWritingBackup() {
        pollWorkflow.setHasUnpublishedChanges(true);
        WorkflowVersion v1 = WorkflowVersion.builder()
                .id("ver-1")
                .organizationId(ORG_ID)
                .workflowDefinitionId("def-1")
                .version(1)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .name("Broken v1")
                .tasks(List.of())
                .build();

        when(repository.findByIdAndOrganizationId("def-1", ORG_ID)).thenReturn(Optional.of(pollWorkflow));
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion(ORG_ID, "def-1", 1))
                .thenReturn(Optional.of(v1));
        doThrow(new ValidationException("Workflow must contain at least one task")).when(validator).validate(any());

        assertThrows(ValidationException.class,
                () -> service.restoreVersion("def-1", 1, RestoreWorkflowVersionRequest.builder().build()));

        verify(versionRepository, never()).save(any());
        verify(repository, never()).save(any());
    }

    @Test
    void publishAndRestore_rejectChangeNoteOver500Chars() {
        String longNote = "x".repeat(501);
        assertThrows(ValidationException.class,
                () -> service.publishWorkflow("def-1", PublishWorkflowRequest.builder().changeNote(longNote).build()));
        assertThrows(ValidationException.class,
                () -> service.restoreVersion("def-1", 1,
                        RestoreWorkflowVersionRequest.builder().changeNote(longNote).build()));
    }

    @Test
    void deleteWorkflowDefinition_deactivatesTriggersDeletesFormsAndRecordsAudit() {
        when(repository.findByIdAndOrganizationId("def-1", ORG_ID)).thenReturn(Optional.of(pollWorkflow));

        service.deleteWorkflowDefinition("def-1");

        verify(triggerActivationService).deactivate("def-1");
        verify(formRegistrationService).deleteForWorkflowDefinition("def-1");
        verify(repository).delete(pollWorkflow);
        verify(workflowAuditService).recordDeleted(pollWorkflow);
    }

    @Test
    void testNode_remainsEphemeralWithoutAuditOrVersionBump() {
        WorkflowExecution exec = new WorkflowExecution();
        exec.setId("exec-test");
        exec.setStatus(WorkflowExecutionStatus.COMPLETED);
        exec.setTaskOutputs(Map.of("t1", Map.of("ok", true)));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(executionService.triggerTestExecution(any(), eq("t1"), any())).thenReturn(exec);

        TestNodeRequest req = new TestNodeRequest();
        req.setTargetTaskId("t1");
        req.setDraftDefinition(buildPollWorkflow("ignored"));

        var res = service.testNode(req);

        assertThat(res.isSuccess()).isTrue();
        verifyNoInteractions(workflowAuditService);
        verifyNoInteractions(versionRepository);
        verify(repository).deleteById(any());
    }

    @Test
    void updateWorkflowDefinition_otherOrganizationWorkflow_isNotFound() {
        when(repository.findByIdAndOrganizationId("other-org-wf", ORG_ID)).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class,
                () -> service.updateWorkflowDefinition("other-org-wf", buildPollWorkflow("other-org-wf")));
        assertThrows(ResourceNotFoundException.class,
                () -> service.publishWorkflow("other-org-wf", null));
        assertThrows(ResourceNotFoundException.class,
                () -> service.unpublishWorkflow("other-org-wf", null));
        assertThrows(ResourceNotFoundException.class,
                () -> service.getVersion("other-org-wf", 1));
        assertThrows(ResourceNotFoundException.class,
                () -> service.restoreVersion("other-org-wf", 1, null));
        assertThrows(ResourceNotFoundException.class,
                () -> service.deleteWorkflowDefinition("other-org-wf"));

        verify(repository, never()).save(any());
    }

    @Test
    void getAllWorkflowDefinitions_returnsAllWorkflows() {
        when(repository.findByOrganizationId(ORG_ID)).thenReturn(List.of(pollWorkflow));

        List<WorkflowDefinition> result = service.getAllWorkflowDefinitions();

        assertThat(result).containsExactly(pollWorkflow);
        verify(repository).findByOrganizationId(ORG_ID);
    }

    @Test
    void getWorkflowDefinitionById_returnsDefinitionById() {
        when(repository.findByIdAndOrganizationId("def-1", ORG_ID)).thenReturn(Optional.of(pollWorkflow));

        Optional<WorkflowDefinition> result = service.getWorkflowDefinitionById("def-1");

        assertThat(result).contains(pollWorkflow);
    }

    @Test
    void listVersions_rejectsUnsupportedSortField() {
        when(repository.findByIdAndOrganizationId("def-1", ORG_ID)).thenReturn(Optional.of(pollWorkflow));

        assertThrows(ValidationException.class, () -> service.listVersions(
                "def-1", true, PageRequest.of(0, 20, Sort.by(Sort.Direction.DESC, "nonExistentField"))));
    }

    private WorkflowDefinition buildPollWorkflow(String id) {
        WorkflowDefinition definition = new WorkflowDefinition();
        definition.setId(id);
        definition.setName("Poll workflow");
        WorkflowTask task = new WorkflowTask();
        task.setTaskId("task_1");
        task.setType(TaskType.HTTP_TASK);
        definition.setTasks(List.of(task));
        definition.setTrigger(TriggerConfig.builder()
                .type(TriggerType.POLL)
                .poll(PollConfig.builder()
                        .active(true)
                        .schedule(PollScheduleConfig.builder()
                                .mode(PollScheduleMode.FIXED_INTERVAL)
                                .intervalSeconds(300L)
                                .build())
                        .http(PollHttpConfig.builder()
                                .url("https://api.example.com/items")
                                .method("GET")
                                .headers(new LinkedHashMap<>(Map.of("Authorization", "Bearer poll-secret")))
                                .build())
                        .build())
                .build());
        return definition;
    }

    private WorkflowDefinition buildWebhookAndPollSecretWorkflow(String id) {
        WorkflowDefinition definition = new WorkflowDefinition();
        definition.setId(id);
        definition.setOrganizationId(ORG_ID);
        definition.setName("Webhook Secret WF");
        WorkflowTask task = new WorkflowTask();
        task.setTaskId("task_1");
        task.setType(TaskType.HTTP_TASK);
        definition.setTasks(List.of(task));
        definition.setTrigger(TriggerConfig.builder()
                .type(TriggerType.WEBHOOK)
                .webhook(WebhookConfig.builder()
                        .active(true)
                        .inbound(WebhookInboundConfig.builder()
                                .verificationMode(WebhookVerificationMode.HMAC_SHA256)
                                .headerName("X-Sig")
                                .secret("real-inbound-secret")
                                .build())
                        .subscribeHttp(PollHttpConfig.builder()
                                .url("https://vendor.example.com/sub")
                                .headers(new LinkedHashMap<>(Map.of("Authorization", "Bearer real-sub-token")))
                                .build())
                        .build())
                .build());
        return definition;
    }
}
