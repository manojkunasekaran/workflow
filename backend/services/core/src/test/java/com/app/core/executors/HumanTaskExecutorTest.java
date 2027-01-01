package com.app.core.executors;

import com.app.common.constant.TaskExecutionStatus;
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
import com.app.common.model.task.parameters.HumanTaskParameters;
import com.app.core.model.ExecutionContext;
import com.app.core.service.PinnedWorkflowDefinitionResolver;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowTaskExecutionRepository;
import com.app.persistence.repository.WorkflowVersionRepository;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class HumanTaskExecutorTest {

    @Mock
    private WorkflowDefinitionRepository definitionRepository;
    @Mock
    private WorkflowVersionRepository workflowVersionRepository;
    @Mock
    private WorkflowTaskExecutionRepository taskExecutionRepository;

    private HumanTaskExecutor executor;
    private WorkflowTask task;
    private HumanTaskParameters params;
    private ExecutionContext context;
    private WorkflowExecution execution;

    @BeforeEach
    void setUp() {
        PinnedWorkflowDefinitionResolver resolver = new PinnedWorkflowDefinitionResolver(
                definitionRepository,
                workflowVersionRepository,
                new WorkflowVersionSnapshotMapper());
        executor = new HumanTaskExecutor(resolver, taskExecutionRepository);

        HumanTaskAction approve = new HumanTaskAction();
        approve.setId("approve");
        approve.setLabel("Approve");
        approve.setOutcome(HumanTaskOutcome.APPROVED);
        approve.setNextTaskId("next_task");

        params = new HumanTaskParameters();
        params.setTitle("Review request");
        params.setAssignee("0123456789abcdef01234567");
        params.setActions(List.of(approve));

        task = new WorkflowTask();
        task.setTaskId("human_1");
        task.setType(TaskType.HUMAN_TASK);
        task.setParameters(params);

        context = ExecutionContext.builder().build();
        execution = new WorkflowExecution();
        execution.setId("exec-1");
        execution.setWorkflowDefinitionId("def-1");
    }

    @Test
    void execute_initialRunPausesWorkflow() {
        when(taskExecutionRepository.findAllByWorkflowExecutionId("exec-1")).thenReturn(List.of());

        TaskExecutionResult result = executor.execute(task, execution, context);

        assertEquals(TaskExecutionResult.Status.PAUSED, result.getStatus());
        HumanTaskExecutionData data = (HumanTaskExecutionData) result.getExecutionData();
        assertEquals("Review request", data.getTitle());
        assertEquals(1, data.getAvailableActions().size());
        assertEquals(1, data.getResponsePolicyVersion());
        assertEquals("0123456789abcdef01234567", data.getAssignee());
    }

    @Test
    void execute_rejectsUnclassifiedExtraFieldsAndUnsupportedAssigneeWithoutPausing() {
        when(taskExecutionRepository.findAllByWorkflowExecutionId("exec-1")).thenReturn(List.of());
        params.setFormSchema(java.util.Map.of("comment", "unclassified"));
        assertEquals(TaskExecutionResult.Status.FAILED, executor.execute(task, execution, context).getStatus());
        params.setFormSchema(null);
        params.setAssignee("reviewer@example.com");
        assertEquals(TaskExecutionResult.Status.FAILED, executor.execute(task, execution, context).getStatus());
    }

    @Test
    void execute_reEntryAfterResponseCompletesWithRouting() {
        HumanTaskExecutionData respondedData = HumanTaskExecutionData.builder()
                .title("Review request")
                .availableActions(params.getActions())
                .currentOutcome(HumanTaskOutcome.APPROVED)
                .actionTaken("approve")
                .respondedBy("user@example.com")
                .respondedAt(Instant.parse("2026-01-01T00:00:00Z"))
                .build();

        WorkflowTaskExecution prior = new WorkflowTaskExecution();
        prior.setTaskType("HUMAN_TASK");
        prior.setTaskDefinitionId("human_1");
        prior.setStatus(TaskExecutionStatus.COMPLETED);
        prior.setEndTime(Instant.parse("2026-01-01T00:00:00Z"));
        prior.setExecutionData(respondedData);

        WorkflowDefinition definition = new WorkflowDefinition();
        definition.setId("def-1");
        definition.setTasks(List.of(task));

        when(taskExecutionRepository.findAllByWorkflowExecutionId("exec-1")).thenReturn(List.of(prior));
        when(definitionRepository.findById("def-1")).thenReturn(Optional.of(definition));

        TaskExecutionResult result = executor.execute(task, execution, context);

        assertEquals(TaskExecutionResult.Status.COMPLETED, result.getStatus());
        assertEquals("next_task", result.getNextTaskId());
    }

    @Test
    void execute_emptyActionsReturnsFailed() {
        params.setActions(List.of());
        when(taskExecutionRepository.findAllByWorkflowExecutionId("exec-1")).thenReturn(List.of());

        TaskExecutionResult result = executor.execute(task, execution, context);

        assertEquals(TaskExecutionResult.Status.FAILED, result.getStatus());
        assertTrue(result.getErrorMessage().contains("at least one action"));
    }

    @Test
    void canExecute_onlyHumanTask() {
        assertTrue(executor.canExecute(TaskType.HUMAN_TASK));
        assertTrue(!executor.canExecute(TaskType.HTTP_TASK));
    }

    @Test
    void execute_reEntryUsesContextWorkflowDefinitionWithoutRepoLookup() {
        HumanTaskAction actionWithoutNext = new HumanTaskAction();
        actionWithoutNext.setId("approve");
        actionWithoutNext.setLabel("Approve");
        actionWithoutNext.setOutcome(HumanTaskOutcome.APPROVED);

        HumanTaskParameters pinnedParams = new HumanTaskParameters();
        pinnedParams.setTitle("Review request");
        pinnedParams.setAssignee("0123456789abcdef01234567");
        pinnedParams.setActions(List.of(actionWithoutNext));
        pinnedParams.setApprovedNextTaskId("pinned_next");

        WorkflowTask pinnedTask = new WorkflowTask();
        pinnedTask.setTaskId("human_1");
        pinnedTask.setType(TaskType.HUMAN_TASK);
        pinnedTask.setParameters(pinnedParams);

        WorkflowDefinition pinnedDefinition = new WorkflowDefinition();
        pinnedDefinition.setId("def-1");
        pinnedDefinition.setTasks(List.of(pinnedTask));

        HumanTaskExecutionData respondedData = HumanTaskExecutionData.builder()
                .title("Review request")
                .availableActions(List.of(actionWithoutNext))
                .currentOutcome(HumanTaskOutcome.APPROVED)
                .actionTaken("approve")
                .respondedBy("user@example.com")
                .respondedAt(Instant.parse("2026-01-01T00:00:00Z"))
                .build();

        WorkflowTaskExecution prior = new WorkflowTaskExecution();
        prior.setTaskType("HUMAN_TASK");
        prior.setTaskDefinitionId("human_1");
        prior.setStatus(TaskExecutionStatus.COMPLETED);
        prior.setEndTime(Instant.parse("2026-01-01T00:00:00Z"));
        prior.setExecutionData(respondedData);

        execution.setWorkflowVersion(1);
        execution.setOrganizationId("org-1");
        ExecutionContext pinnedContext = ExecutionContext.builder()
                .workflowDefinition(pinnedDefinition)
                .organizationId("org-1")
                .build();

        when(taskExecutionRepository.findAllByWorkflowExecutionId("exec-1")).thenReturn(List.of(prior));

        TaskExecutionResult result = executor.execute(pinnedTask, execution, pinnedContext);

        assertEquals(TaskExecutionResult.Status.COMPLETED, result.getStatus());
        assertEquals("pinned_next", result.getNextTaskId());
        verifyNoInteractions(definitionRepository, workflowVersionRepository);
    }

    @Test
    void execute_reEntryWithoutContextDefinitionResolvesPinnedWorkflowVersion() {
        HumanTaskAction actionWithoutNext = new HumanTaskAction();
        actionWithoutNext.setId("approve");
        actionWithoutNext.setLabel("Approve");
        actionWithoutNext.setOutcome(HumanTaskOutcome.APPROVED);

        HumanTaskParameters pinnedParams = new HumanTaskParameters();
        pinnedParams.setTitle("Review request");
        pinnedParams.setAssignee("0123456789abcdef01234567");
        pinnedParams.setActions(List.of(actionWithoutNext));
        pinnedParams.setApprovedNextTaskId("v2_approved_next");

        WorkflowTask pinnedTask = new WorkflowTask();
        pinnedTask.setTaskId("human_1");
        pinnedTask.setType(TaskType.HUMAN_TASK);
        pinnedTask.setParameters(pinnedParams);

        WorkflowVersion pinnedVersion = WorkflowVersion.builder()
                .organizationId("org-1")
                .workflowDefinitionId("def-1")
                .version(2)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .name("Pinned v2")
                .tasks(List.of(pinnedTask))
                .build();

        HumanTaskExecutionData respondedData = HumanTaskExecutionData.builder()
                .title("Review request")
                .availableActions(List.of(actionWithoutNext))
                .currentOutcome(HumanTaskOutcome.APPROVED)
                .actionTaken("approve")
                .respondedBy("user@example.com")
                .respondedAt(Instant.parse("2026-01-01T00:00:00Z"))
                .build();

        WorkflowTaskExecution prior = new WorkflowTaskExecution();
        prior.setTaskType("HUMAN_TASK");
        prior.setTaskDefinitionId("human_1");
        prior.setStatus(TaskExecutionStatus.COMPLETED);
        prior.setEndTime(Instant.parse("2026-01-01T00:00:00Z"));
        prior.setExecutionData(respondedData);

        execution.setOrganizationId("org-1");
        execution.setWorkflowVersion(2);

        when(taskExecutionRepository.findAllByWorkflowExecutionId("exec-1")).thenReturn(List.of(prior));
        when(workflowVersionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-1", "def-1", 2))
                .thenReturn(Optional.of(pinnedVersion));

        TaskExecutionResult result = executor.execute(pinnedTask, execution, context);

        assertEquals(TaskExecutionResult.Status.COMPLETED, result.getStatus());
        assertEquals("v2_approved_next", result.getNextTaskId());
        verify(workflowVersionRepository).findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-1", "def-1", 2);
        verifyNoInteractions(definitionRepository);
    }

    @Test
    void execute_reEntryWithMissingPinnedVersionThrowsAndDoesNotFallbackToDraft() {
        HumanTaskExecutionData respondedData = HumanTaskExecutionData.builder()
                .title("Review request")
                .availableActions(params.getActions())
                .currentOutcome(HumanTaskOutcome.APPROVED)
                .actionTaken("approve")
                .respondedBy("user@example.com")
                .respondedAt(Instant.parse("2026-01-01T00:00:00Z"))
                .build();

        WorkflowTaskExecution prior = new WorkflowTaskExecution();
        prior.setTaskType("HUMAN_TASK");
        prior.setTaskDefinitionId("human_1");
        prior.setStatus(TaskExecutionStatus.COMPLETED);
        prior.setEndTime(Instant.parse("2026-01-01T00:00:00Z"));
        prior.setExecutionData(respondedData);

        execution.setOrganizationId("org-1");
        execution.setWorkflowVersion(99);

        when(taskExecutionRepository.findAllByWorkflowExecutionId("exec-1")).thenReturn(List.of(prior));
        when(workflowVersionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-1", "def-1", 99))
                .thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class, () -> executor.execute(task, execution, context));
        verifyNoInteractions(definitionRepository);
    }
}
