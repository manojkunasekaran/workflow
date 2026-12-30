package com.app.core.service;

import com.app.common.constant.WorkflowExecutionStatus;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowExecution;
import com.app.common.entity.WorkflowTaskExecution;
import com.app.common.model.task.TaskType;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.task.execution.TaskExecutionResult;
import com.app.execution.events.ExecutionEventPublisher;
import com.app.persistence.repository.WorkflowExecutionRepository;
import com.app.persistence.repository.WorkflowTaskExecutionRepository;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WorkflowEngineAtomicClaimTest {

    @Test
    void simultaneousDeliveriesAgainstSameQueuedStateOnlyRunOneTask() throws Exception {
        WorkflowExecutionRepository repository = mock(WorkflowExecutionRepository.class);
        WorkflowTaskExecutionRepository taskRepository = mock(WorkflowTaskExecutionRepository.class);
        PinnedWorkflowDefinitionResolver resolver = mock(PinnedWorkflowDefinitionResolver.class);
        ExecutionEventPublisher events = mock(ExecutionEventPublisher.class);
        TaskExecutor taskExecutor = mock(TaskExecutor.class);

        AtomicReference<WorkflowExecutionStatus> status = new AtomicReference<>(WorkflowExecutionStatus.QUEUED);
        CountDownLatch bothResolved = new CountDownLatch(2);
        CountDownLatch finished = new CountDownLatch(1);
        WorkflowTask task = new WorkflowTask();
        task.setTaskId("one");
        task.setType(TaskType.HTTP_TASK);
        WorkflowDefinition definition = WorkflowDefinition.builder().id("definition").tasks(List.of(task)).build();

        // Each repository read returns a distinct snapshot, like separate Mongo clients.
        when(repository.findById("execution")).thenAnswer(invocation -> Optional.of(execution(status.get())));
        when(resolver.resolveForExecution(any())).thenAnswer(invocation -> {
            bothResolved.countDown();
            assertTrue(bothResolved.await(5, TimeUnit.SECONDS));
            return definition;
        });
        when(repository.claimRunning(eq("execution"), eq(WorkflowExecutionStatus.QUEUED)))
                .thenAnswer(invocation -> status.compareAndSet(WorkflowExecutionStatus.QUEUED,
                        WorkflowExecutionStatus.RUNNING) ? 1L : 0L);
        when(repository.save(any())).thenAnswer(invocation -> {
            WorkflowExecution saved = invocation.getArgument(0);
            status.set(saved.getStatus());
            finished.countDown();
            return saved;
        });
        when(taskRepository.findAllByWorkflowExecutionId("execution")).thenReturn(List.of());
        when(taskRepository.save(any())).thenAnswer(invocation -> {
            WorkflowTaskExecution saved = invocation.getArgument(0);
            saved.setId("task-execution");
            return saved;
        });
        when(taskExecutor.canExecute(TaskType.HTTP_TASK)).thenReturn(true);
        when(taskExecutor.execute(any(), any(), any())).thenReturn(TaskExecutionResult.builder()
                .status(TaskExecutionResult.Status.COMPLETED).build());

        WorkflowEngine first = engine(repository, taskRepository, resolver, events, taskExecutor);
        WorkflowEngine second = engine(repository, taskRepository, resolver, events, taskExecutor);
        try (var callers = Executors.newFixedThreadPool(2)) {
            var one = callers.submit(() -> first.processExecution("execution"));
            var two = callers.submit(() -> second.processExecution("execution"));
            one.get(10, TimeUnit.SECONDS);
            two.get(10, TimeUnit.SECONDS);
            assertTrue(finished.await(10, TimeUnit.SECONDS));
            assertEquals(WorkflowExecutionStatus.COMPLETED, status.get());
            verify(repository, times(2)).claimRunning("execution", WorkflowExecutionStatus.QUEUED);
            verify(taskExecutor, times(1)).execute(any(), any(), any());
            verify(repository, times(1)).save(any());
        } finally {
            first.shutdown();
            second.shutdown();
        }
    }

    @Test
    void ineligibleStatesAndLostClaimsDoNotScheduleWork() {
        WorkflowExecutionRepository repository = mock(WorkflowExecutionRepository.class);
        WorkflowTaskExecutionRepository taskRepository = mock(WorkflowTaskExecutionRepository.class);
        PinnedWorkflowDefinitionResolver resolver = mock(PinnedWorkflowDefinitionResolver.class);
        ExecutionEventPublisher events = mock(ExecutionEventPublisher.class);
        TaskExecutor taskExecutor = mock(TaskExecutor.class);
        WorkflowEngine engine = engine(repository, taskRepository, resolver, events, taskExecutor);
        try {
            for (WorkflowExecutionStatus status : List.of(WorkflowExecutionStatus.RUNNING,
                    WorkflowExecutionStatus.COMPLETED, WorkflowExecutionStatus.FAILED)) {
                when(repository.findById("execution")).thenReturn(Optional.of(execution(status)));
                engine.processExecution("execution");
            }
            when(repository.findById("execution")).thenReturn(Optional.of(execution(null)));
            engine.processExecution("execution");
            verifyNoInteractions(resolver);
            verify(repository, never()).claimRunning(any(), any());

            when(repository.findById("execution")).thenReturn(Optional.of(execution(WorkflowExecutionStatus.PAUSED)));
            when(resolver.resolveForExecution(any())).thenReturn(WorkflowDefinition.builder().build());
            when(repository.claimRunning("execution", WorkflowExecutionStatus.PAUSED)).thenReturn(0L);
            engine.processExecution("execution");
            verify(repository).claimRunning("execution", WorkflowExecutionStatus.PAUSED);
            verify(repository, never()).save(any());
            verifyNoInteractions(taskExecutor, events);
        } finally {
            engine.shutdown();
        }
    }

    private static WorkflowExecution execution(WorkflowExecutionStatus status) {
        WorkflowExecution execution = new WorkflowExecution();
        execution.setId("execution");
        execution.setWorkflowId("definition");
        execution.setWorkflowDefinitionId("definition");
        execution.setStatus(status);
        execution.setStartTime(Instant.now());
        execution.setTaskExecutionSummaries(new ArrayList<>());
        return execution;
    }

    private static WorkflowEngine engine(WorkflowExecutionRepository repository,
            WorkflowTaskExecutionRepository taskRepository, PinnedWorkflowDefinitionResolver resolver,
            ExecutionEventPublisher events, TaskExecutor executor) {
        return new WorkflowEngine(List.of(executor), repository, taskRepository, resolver, events, 1, 2, 10, 1000);
    }
}
