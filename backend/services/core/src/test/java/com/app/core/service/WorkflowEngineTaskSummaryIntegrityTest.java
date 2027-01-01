package com.app.core.service;

import com.app.common.constant.ExecutionProtocol;
import com.app.common.constant.WorkflowExecutionStatus;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowExecution;
import com.app.common.entity.WorkflowTaskExecution;
import com.app.common.model.task.TaskType;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.task.execution.TaskExecutionResult;
import com.app.common.model.task.parameters.BranchTaskParameters;
import com.app.common.model.task.parameters.HttpTaskParameters;
import com.app.common.model.task.parameters.JoinMergeMode;
import com.app.common.model.task.parameters.JoinTaskParameters;
import com.app.common.model.task.parameters.JoinWaitPolicy;
import com.app.core.executors.BranchTaskExecutor;
import com.app.core.executors.JoinTaskExecutor;
import com.app.core.model.ExecutionContext;
import com.app.execution.events.ExecutionEventPublisher;
import com.app.persistence.repository.WorkflowExecutionRepository;
import com.app.persistence.repository.WorkflowTaskExecutionRepository;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WorkflowEngineTaskSummaryIntegrityTest {
    private static final int PARALLELISM = 24;

    @Test
    void concurrentDistinctTaskSavesRetainEverySummaryOnPlainArrayList() throws Exception {
        WorkflowExecution execution = execution("canonical-definition");
        // Use the same ordinary ArrayList shape as a reloaded root, with spare
        // capacity to isolate lost concurrent append/size updates from growth.
        execution.setTaskExecutionSummaries(new ArrayList<>(PARALLELISM * 40));
        assertConcurrentSavesPreserved(execution, 40);
    }

    @Test
    void concurrentDistinctTaskSavesInitializeMissingSummaryList() throws Exception {
        WorkflowExecution execution = execution("canonical-definition");
        execution.setTaskExecutionSummaries(null);
        assertConcurrentSavesPreserved(execution, 5);
    }

    @Test
    void taskRecordUsesCanonicalDefinitionIdWithLegacyFallbackOnly() {
        for (String definitionId : Arrays.asList("canonical-definition", null, " ")) {
            WorkflowExecution execution = execution(definitionId);
            Map<String, WorkflowTaskExecution> persisted = new ConcurrentHashMap<>();
            WorkflowTaskExecutionRepository taskRepository = mock(WorkflowTaskExecutionRepository.class);
            when(taskRepository.findAllByWorkflowExecutionId(execution.getId())).thenReturn(List.of());
            when(taskRepository.save(any(WorkflowTaskExecution.class))).thenAnswer(invocation ->
                    record(invocation.getArgument(0), persisted));
            WorkflowEngine engine = engine(taskRepository, mock(WorkflowExecutionRepository.class),
                    mock(PinnedWorkflowDefinitionResolver.class));
            try {
                engine.executeSubTask(http("step"), execution, context(execution));
                assertEquals(1, persisted.size());
                String expectedDefinition = definitionId == null || definitionId.isBlank()
                        ? "legacy-workflow" : definitionId;
                assertEquals(expectedDefinition, persisted.get("attempt-step").getWorkflowDefinitionId());
                assertSummaryRecords(execution, persisted, 1);
            } finally {
                engine.shutdown();
            }
        }
    }

    @Test
    void rootProcessorPersistsAllKnownBranchAndJoinSummaries() throws Exception {
        WorkflowExecution root = execution("canonical-definition");
        WorkflowTask branch = new WorkflowTask();
        branch.setTaskId("split");
        branch.setType(TaskType.BRANCH);
        branch.setNextTaskId("join");
        BranchTaskParameters params = new BranchTaskParameters();
        params.setBranches(List.of(branch("Left", "left"), branch("Right", "right")));
        branch.setParameters(params);
        WorkflowTask join = new WorkflowTask();
        join.setTaskId("join");
        join.setType(TaskType.JOIN);
        join.setNextTaskId("after");
        join.setParameters(JoinTaskParameters.builder()
                .inboundTaskIds(List.of("left", "right"))
                .waitPolicy(JoinWaitPolicy.ALL)
                .mergeMode(JoinMergeMode.PASS_THROUGH)
                .nextTaskId("after").build());
        WorkflowDefinition definition = WorkflowDefinition.builder()
                .id(root.getWorkflowDefinitionId())
                .tasks(List.of(branch, join, http("left"), http("right"), http("after"))).build();
        PinnedWorkflowDefinitionResolver resolver = mock(PinnedWorkflowDefinitionResolver.class);
        when(resolver.resolveForExecution(root)).thenReturn(definition);
        WorkflowExecutionRepository rootRepository = mock(WorkflowExecutionRepository.class);
        when(rootRepository.findLegacyById(root.getId())).thenReturn(Optional.of(root));
        when(rootRepository.findLegacyByIdAndOrganizationId(root.getId(), "org-1")).thenReturn(Optional.of(root));
        // Combined QA includes #13's atomic persisted RUNNING claim.
        when(rootRepository.claimLegacyRunning(root.getId(), "org-1", WorkflowExecutionStatus.QUEUED)).thenReturn(1L);
        CountDownLatch terminalPersisted = new CountDownLatch(1);
        when(rootRepository.save(any(WorkflowExecution.class))).thenAnswer(invocation -> {
            WorkflowExecution saved = invocation.getArgument(0);
            if (saved.getStatus() == WorkflowExecutionStatus.COMPLETED ||
                    saved.getStatus() == WorkflowExecutionStatus.FAILED) {
                terminalPersisted.countDown();
            }
            return saved;
        });

        Map<String, WorkflowTaskExecution> persisted = new ConcurrentHashMap<>();
        WorkflowTaskExecutionRepository taskRepository = mock(WorkflowTaskExecutionRepository.class);
        when(taskRepository.findAllByWorkflowExecutionId(root.getId())).thenReturn(List.of());
        when(taskRepository.save(any(WorkflowTaskExecution.class))).thenAnswer(invocation ->
                record(invocation.getArgument(0), persisted));
        WorkflowEngine engine = engine(taskRepository, rootRepository, resolver);
        try {
            engine.processExecution(root.getId());
            assertTrue(terminalPersisted.await(10, TimeUnit.SECONDS), "Root terminal save missing");
            assertEquals(WorkflowExecutionStatus.COMPLETED, root.getStatus());
            assertEquals(Set.of("split", "left", "right", "join", "after"),
                    persisted.values().stream().map(WorkflowTaskExecution::getTaskDefinitionId).collect(Collectors.toSet()));
            assertSummaryRecords(root, persisted, 5);
            assertTrue(persisted.values().stream().allMatch(record ->
                    "canonical-definition".equals(record.getWorkflowDefinitionId())));
        } finally {
            engine.shutdown();
        }
    }

    private void assertConcurrentSavesPreserved(WorkflowExecution execution, int rounds) throws Exception {
        Map<String, WorkflowTaskExecution> persisted = new ConcurrentHashMap<>();
        WorkflowTaskExecutionRepository taskRepository = mock(WorkflowTaskExecutionRepository.class);
        when(taskRepository.findAllByWorkflowExecutionId(execution.getId())).thenReturn(List.of());
        CyclicBarrier simultaneousReturnFromSave = new CyclicBarrier(PARALLELISM);
        when(taskRepository.save(any(WorkflowTaskExecution.class))).thenAnswer(invocation -> {
            WorkflowTaskExecution saved = record(invocation.getArgument(0), persisted);
            // The independent, thread-safe persistence mock completes all saves
            // before letting the actual engine code append to the shared root.
            simultaneousReturnFromSave.await(10, TimeUnit.SECONDS);
            return saved;
        });
        WorkflowEngine engine = engine(taskRepository, mock(WorkflowExecutionRepository.class),
                mock(PinnedWorkflowDefinitionResolver.class));
        ExecutorService callers = Executors.newFixedThreadPool(PARALLELISM);
        try {
            for (int round = 0; round < rounds; round++) {
                List<Future<TaskExecutionResult>> futures = new ArrayList<>();
                for (int n = 0; n < PARALLELISM; n++) {
                    WorkflowTask task = http("step-" + round + "-" + n);
                    futures.add(callers.submit(() -> engine.executeSubTask(task, execution, context(execution))));
                }
                for (Future<TaskExecutionResult> future : futures) {
                    assertEquals(TaskExecutionResult.Status.COMPLETED, future.get(10, TimeUnit.SECONDS).getStatus());
                }
                assertSummaryRecords(execution, persisted, (round + 1) * PARALLELISM);
            }
        } finally {
            callers.shutdownNow();
            engine.shutdown();
        }
    }

    private static void assertSummaryRecords(WorkflowExecution execution,
                                             Map<String, WorkflowTaskExecution> persisted, int expected) {
        assertEquals(expected, persisted.size(), "Independent recorded attempts");
        List<WorkflowExecution.TaskExecutionSummary> summaries = execution.getTaskExecutionSummaries();
        assertNotNull(summaries);
        assertEquals(expected, summaries.size(), "Root summary cardinality must match recorded attempts");
        assertTrue(summaries.stream().allMatch(summary -> summary != null &&
                persisted.containsKey(summary.getTaskExecutionId()) &&
                summary.getTaskDefinitionId().equals(persisted.get(summary.getTaskExecutionId()).getTaskDefinitionId()) &&
                summary.getStatus() == persisted.get(summary.getTaskExecutionId()).getStatus()));
        assertEquals(persisted.keySet(), summaries.stream()
                .map(WorkflowExecution.TaskExecutionSummary::getTaskExecutionId).collect(Collectors.toSet()));
    }

    private static WorkflowTaskExecution record(WorkflowTaskExecution saved, Map<String, WorkflowTaskExecution> persisted) {
        saved.setId("attempt-" + saved.getTaskDefinitionId());
        assertNull(persisted.putIfAbsent(saved.getId(), saved), "Unexpected duplicate save");
        return saved;
    }

    private static WorkflowExecution execution(String definitionId) {
        WorkflowExecution root = new WorkflowExecution();
        root.setId("execution-summary-test");
        root.setExecutionProtocol(ExecutionProtocol.LEGACY_V1);
        root.setOrganizationId("org-1");
        root.setWorkflowId("legacy-workflow");
        root.setWorkflowDefinitionId(definitionId);
        root.setStatus(WorkflowExecutionStatus.QUEUED);
        return root;
    }

    private static ExecutionContext context(WorkflowExecution execution) {
        return ExecutionContext.builder().workflowExecutionId(execution.getId()).build();
    }

    private static WorkflowTask http(String id) {
        WorkflowTask task = new WorkflowTask();
        task.setTaskId(id);
        task.setType(TaskType.HTTP_TASK);
        task.setParameters(new HttpTaskParameters());
        return task;
    }

    private static BranchTaskParameters.ParallelBranch branch(String name, String task) {
        BranchTaskParameters.ParallelBranch branch = new BranchTaskParameters.ParallelBranch();
        branch.setBranchName(name);
        branch.setStartTaskId(task);
        return branch;
    }

    private static WorkflowEngine engine(WorkflowTaskExecutionRepository taskRepository,
                                         WorkflowExecutionRepository rootRepository,
                                         PinnedWorkflowDefinitionResolver resolver) {
        TaskExecutor taskExecutor = new TaskExecutor() {
            @Override
            public boolean canExecute(TaskType type) {
                return type == TaskType.HTTP_TASK;
            }

            @Override
            public TaskExecutionResult execute(WorkflowTask task, WorkflowExecution execution, ExecutionContext context) {
                return TaskExecutionResult.builder().status(TaskExecutionResult.Status.COMPLETED).build();
            }
        };
        return new WorkflowEngine(List.of(new BranchTaskExecutor(), new JoinTaskExecutor(), taskExecutor),
                rootRepository, taskRepository, resolver, mock(ExecutionEventPublisher.class), 4, 8, 50, 300_000L);
    }
}
