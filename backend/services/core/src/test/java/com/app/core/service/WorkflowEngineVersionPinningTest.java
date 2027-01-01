package com.app.core.service;

import com.app.common.constant.TaskExecutionStatus;
import com.app.common.constant.WorkflowExecutionStatus;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowExecution;
import com.app.common.entity.WorkflowTaskExecution;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.model.task.HumanTaskAction;
import com.app.common.model.task.HumanTaskOutcome;
import com.app.common.model.task.TaskType;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.task.execution.HumanTaskExecutionData;
import com.app.common.model.task.execution.TaskExecutionResult;
import com.app.common.model.task.parameters.HttpTaskParameters;
import com.app.common.model.task.parameters.HumanTaskParameters;
import com.app.common.model.variable.VariableValue;
import com.app.core.executors.HumanTaskExecutor;
import com.app.core.model.ExecutionContext;
import com.app.execution.events.ExecutionEventPublisher;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowExecutionRepository;
import com.app.persistence.repository.WorkflowTaskExecutionRepository;
import com.app.persistence.repository.WorkflowVersionRepository;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WorkflowEngineVersionPinningTest {

    @Mock
    private WorkflowDefinitionRepository definitionRepository;
    @Mock
    private WorkflowVersionRepository workflowVersionRepository;
    @Mock
    private WorkflowExecutionRepository executionRepository;
    @Mock
    private WorkflowTaskExecutionRepository taskExecutionRepository;
    @Mock
    private ExecutionEventPublisher eventPublisher;

    private List<String> executedTaskIds;
    private List<String> capturedEnvVariables;
    private WorkflowEngine engine;
    private WorkflowExecution execution;

    @BeforeEach
    void setUp() {
        executedTaskIds = new CopyOnWriteArrayList<>();
        capturedEnvVariables = new CopyOnWriteArrayList<>();

        TaskExecutor recordingExecutor = new TaskExecutor() {
            @Override
            public boolean canExecute(TaskType taskType) {
                return taskType == TaskType.HTTP_TASK;
            }

            @Override
            public TaskExecutionResult execute(WorkflowTask task, WorkflowExecution exec, ExecutionContext context) {
                executedTaskIds.add(task.getTaskId());
                Object envVar = context.getWorkflowVariables().get("env") != null
                        ? context.getWorkflowVariables().get("env").getValue()
                        : null;
                if (envVar != null) {
                    capturedEnvVariables.add(String.valueOf(envVar));
                }
                return TaskExecutionResult.builder()
                        .status(TaskExecutionResult.Status.COMPLETED)
                        .output(Map.of("ok", true))
                        .build();
            }
        };

        PinnedWorkflowDefinitionResolver resolver = new PinnedWorkflowDefinitionResolver(
                definitionRepository,
                workflowVersionRepository,
                new WorkflowVersionSnapshotMapper());

        engine = new WorkflowEngine(
                List.of(recordingExecutor),
                executionRepository,
                taskExecutionRepository,
                resolver,
                eventPublisher,
                2,
                4,
                20,
                30_000L);

        execution = new WorkflowExecution();
        execution.setId("exec-pin-1");
        execution.setWorkflowId("wf-1");
        execution.setWorkflowDefinitionId("def-1");
        execution.setStatus(WorkflowExecutionStatus.QUEUED);
        execution.setTaskOutputs(new ConcurrentHashMap<>());
        execution.setTaskExecutionSummaries(new ArrayList<>());

        lenient().when(executionRepository.claimRunning(any(), any())).thenAnswer(invocation -> {
            WorkflowExecutionStatus expected = invocation.getArgument(1);
            synchronized (execution) {
                if (execution.getStatus() != expected) {
                    return 0L;
                }
                execution.setStatus(WorkflowExecutionStatus.RUNNING);
                execution.setEndTime(null);
                return 1L;
            }
        });

        when(executionRepository.findById("exec-pin-1")).thenReturn(Optional.of(execution));
        lenient().when(taskExecutionRepository.findAllByWorkflowExecutionId("exec-pin-1")).thenReturn(List.of());
        lenient().when(taskExecutionRepository.save(any(WorkflowTaskExecution.class))).thenAnswer(inv -> {
            WorkflowTaskExecution saved = inv.getArgument(0);
            saved.setId("te-" + executedTaskIds.size());
            return saved;
        });
    }

    @Test
    void processExecution_withPinnedVersionAndOrg_executesSnapshotIgnoringMutatedDraft() throws Exception {
        execution.setOrganizationId("org-1");
        execution.setWorkflowVersion(2);

        WorkflowVersion pinned = WorkflowVersion.builder()
                .organizationId("org-1")
                .workflowDefinitionId("def-1")
                .version(2)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .name("Pinned v2")
                .tasks(List.of(httpTask("pinned_task_1"), httpTask("pinned_task_2")))
                .variables(Map.of("env", VariableValue.ofString("env", "prod-v2")))
                .build();

        when(workflowVersionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-1", "def-1", 2))
                .thenReturn(Optional.of(pinned));

        engine.processExecution("exec-pin-1");
        WorkflowEngineBranchJoinTestSupport.awaitTerminalStatus(execution, 10_000);

        assertThat(execution.getStatus()).isEqualTo(WorkflowExecutionStatus.COMPLETED);
        assertThat(executedTaskIds).containsExactly("pinned_task_1", "pinned_task_2");
        assertThat(capturedEnvVariables).containsExactly("prod-v2", "prod-v2");
        verify(workflowVersionRepository).findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-1", "def-1", 2);
        verifyNoInteractions(definitionRepository);
    }

    @Test
    void processExecution_withPinnedVersionAndNullOrg_usesLegacyVersionLookup() throws Exception {
        execution.setOrganizationId(null);
        execution.setWorkflowVersion(1);

        WorkflowVersion pinned = WorkflowVersion.builder()
                .organizationId("org-1")
                .workflowDefinitionId("def-1")
                .version(1)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .name("Pinned v1")
                .tasks(List.of(httpTask("legacy_pinned_task")))
                .build();

        when(workflowVersionRepository.findByWorkflowDefinitionIdAndVersion("def-1", 1))
                .thenReturn(Optional.of(pinned));

        engine.processExecution("exec-pin-1");
        WorkflowEngineBranchJoinTestSupport.awaitTerminalStatus(execution, 10_000);

        assertThat(execution.getStatus()).isEqualTo(WorkflowExecutionStatus.COMPLETED);
        assertThat(executedTaskIds).containsExactly("legacy_pinned_task");
        verify(workflowVersionRepository).findByWorkflowDefinitionIdAndVersion("def-1", 1);
        verifyNoInteractions(definitionRepository);
    }

    @Test
    void processExecution_missingPinnedVersion_throwsWithoutSavingRunningAndDoesNotFallbackToDraft() {
        execution.setOrganizationId("org-1");
        execution.setWorkflowVersion(7);

        when(workflowVersionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-1", "def-1", 7))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> engine.processExecution("exec-pin-1"))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessageContaining("WorkflowVersion");

        assertThat(execution.getStatus()).isEqualTo(WorkflowExecutionStatus.QUEUED);
        verify(executionRepository, never()).save(any());
        verify(executionRepository, never()).claimRunning(any(), any());
        verifyNoInteractions(definitionRepository, eventPublisher);
    }

    @Test
    void processExecution_nullVersionWithOrg_loadsOrgScopedDraft() throws Exception {
        execution.setOrganizationId("org-1");
        execution.setWorkflowVersion(null);

        WorkflowDefinition draft = WorkflowDefinition.builder()
                .id("def-1")
                .organizationId("org-1")
                .name("Draft")
                .tasks(List.of(httpTask("draft_task")))
                .build();

        when(definitionRepository.findByIdAndOrganizationId("def-1", "org-1"))
                .thenReturn(Optional.of(draft));

        engine.processExecution("exec-pin-1");
        WorkflowEngineBranchJoinTestSupport.awaitTerminalStatus(execution, 10_000);

        assertThat(execution.getStatus()).isEqualTo(WorkflowExecutionStatus.COMPLETED);
        assertThat(executedTaskIds).containsExactly("draft_task");
        verify(definitionRepository).findByIdAndOrganizationId("def-1", "org-1");
        verifyNoInteractions(workflowVersionRepository);
    }

    @Test
    void processExecution_pauseAndResume_preservesPinnedVersionEvenWhenDraftChanges() throws Exception {
        execution.setOrganizationId("org-1");
        execution.setWorkflowVersion(2);

        HumanTaskAction approve = new HumanTaskAction();
        approve.setId("approve");
        approve.setLabel("Approve");
        approve.setOutcome(HumanTaskOutcome.APPROVED);
        approve.setNextTaskId("pinned_after_pause");

        HumanTaskParameters humanParams = new HumanTaskParameters();
        humanParams.setTitle("Approve v2");
        humanParams.setAssignee("0123456789abcdef01234567");
        humanParams.setActions(List.of(approve));

        WorkflowTask humanTask = new WorkflowTask();
        humanTask.setTaskId("human_1");
        humanTask.setType(TaskType.HUMAN_TASK);
        humanTask.setParameters(humanParams);

        WorkflowVersion pinnedV2 = WorkflowVersion.builder()
                .organizationId("org-1")
                .workflowDefinitionId("def-1")
                .version(2)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .name("Pinned v2")
                .tasks(List.of(humanTask, httpTask("pinned_after_pause")))
                .variables(Map.of("env", VariableValue.ofString("env", "pinned-v2")))
                .build();

        PinnedWorkflowDefinitionResolver resolver = new PinnedWorkflowDefinitionResolver(
                definitionRepository,
                workflowVersionRepository,
                new WorkflowVersionSnapshotMapper());

        TaskExecutor recordingHttp = new TaskExecutor() {
            @Override
            public boolean canExecute(TaskType taskType) {
                return taskType == TaskType.HTTP_TASK;
            }

            @Override
            public TaskExecutionResult execute(WorkflowTask task, WorkflowExecution exec, ExecutionContext context) {
                executedTaskIds.add(task.getTaskId());
                Object envVar = context.getWorkflowVariables().get("env") != null
                        ? context.getWorkflowVariables().get("env").getValue()
                        : null;
                if (envVar != null) {
                    capturedEnvVariables.add(String.valueOf(envVar));
                }
                return TaskExecutionResult.builder()
                        .status(TaskExecutionResult.Status.COMPLETED)
                        .output(Map.of("ok", true))
                        .build();
            }
        };

        WorkflowEngine pauseResumeEngine = new WorkflowEngine(
                List.of(new HumanTaskExecutor(resolver, taskExecutionRepository), recordingHttp),
                executionRepository,
                taskExecutionRepository,
                resolver,
                eventPublisher,
                2,
                4,
                20,
                30_000L);
        try {
            when(workflowVersionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-1", "def-1", 2))
                    .thenReturn(Optional.of(pinnedV2));

            // 1. Initial run pauses at human_1
            pauseResumeEngine.processExecution("exec-pin-1");
            awaitStatus(execution, WorkflowExecutionStatus.PAUSED, 10_000);
            assertThat(execution.getCurrentTaskId()).isEqualTo("human_1");
            assertThat(execution.getWorkflowVersion()).isEqualTo(2);

            // 2. Simulate Draft WorkflowDefinition being mutated between pause & resume
            WorkflowDefinition mutatedDraft = WorkflowDefinition.builder()
                    .id("def-1")
                    .organizationId("org-1")
                    .name("Mutated Draft v3")
                    .tasks(List.of(httpTask("mutated_draft_task")))
                    .variables(Map.of("env", VariableValue.ofString("env", "mutated-draft")))
                    .build();
            lenient().when(definitionRepository.findByIdAndOrganizationId("def-1", "org-1"))
                    .thenReturn(Optional.of(mutatedDraft));

            // 3. Simulate API recording human response and resuming execution
            HumanTaskExecutionData respondedData = HumanTaskExecutionData.builder()
                    .title("Approve v2")
                    .availableActions(List.of(approve))
                    .currentOutcome(HumanTaskOutcome.APPROVED)
                    .actionTaken("approve")
                    .assignee("0123456789abcdef01234567")
                    .responsePolicyVersion(1)
                    .respondedBy("0123456789abcdef01234567")
                    .respondedAt(java.time.Instant.EPOCH)
                    .build();
            WorkflowTaskExecution priorHuman = new WorkflowTaskExecution();
            priorHuman.setId("te-human-1");
            priorHuman.setTaskType("HUMAN_TASK");
            priorHuman.setTaskDefinitionId("human_1");
            priorHuman.setStatus(TaskExecutionStatus.COMPLETED);
            priorHuman.setExecutionData(respondedData);

            when(taskExecutionRepository.findAllByWorkflowExecutionId("exec-pin-1")).thenReturn(List.of(priorHuman));
            execution.setStatus(WorkflowExecutionStatus.QUEUED);

            pauseResumeEngine.processExecution("exec-pin-1");
            WorkflowEngineBranchJoinTestSupport.awaitTerminalStatus(execution, 10_000);

            assertThat(execution.getStatus()).isEqualTo(WorkflowExecutionStatus.COMPLETED);
            assertThat(execution.getWorkflowVersion()).isEqualTo(2);
            assertThat(executedTaskIds).containsExactly("pinned_after_pause");
            assertThat(capturedEnvVariables).containsExactly("pinned-v2");
            verifyNoInteractions(definitionRepository);
        } finally {
            pauseResumeEngine.shutdown();
        }
    }

    private static void awaitStatus(WorkflowExecution execution, WorkflowExecutionStatus target, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (target.equals(execution.getStatus())) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Timed out waiting for status " + target + ", actual=" + execution.getStatus());
    }

    private static WorkflowTask httpTask(String taskId) {
        WorkflowTask task = new WorkflowTask();
        task.setTaskId(taskId);
        task.setType(TaskType.HTTP_TASK);
        task.setParameters(new HttpTaskParameters());
        return task;
    }
}
