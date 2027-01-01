package com.app.common.model;

import com.app.common.constant.TaskExecutionStatus;
import com.app.common.constant.WorkflowExecutionStatus;
import com.app.common.model.trigger.TriggerType;
import org.springframework.data.annotation.Id;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Inclusion-projected root execution history. Deliberately not a WorkflowExecution:
 * neither triggerInputs, taskOutputs, tenant identifiers nor full task entities belong here.
 */
public record ExecutionListSummary(
        @Id String id,
        String workflowId,
        String workflowDefinitionId,
        Integer workflowVersion,
        TriggerType triggeredBy,
        WorkflowExecutionStatus status,
        Instant startTime,
        Instant endTime,
        String currentTaskId,
        String nextTaskId,
        List<TaskSummary> taskExecutionSummaries) {
    public ExecutionListSummary {
        requireRouteId(id);
        // A versioned row may carry only workflowDefinitionId; the list never resolves another scope.
        requireRouteId(workflowDefinitionId != null ? workflowDefinitionId : workflowId);
        Objects.requireNonNull(status);
        taskExecutionSummaries = taskExecutionSummaries == null ? List.of() : List.copyOf(taskExecutionSummaries);
    }

    private static void requireRouteId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,128}")) {
            throw new IllegalArgumentException("Invalid execution history metadata");
        }
    }

    public record TaskSummary(String taskDefinitionId, TaskExecutionStatus status) {
        public TaskSummary { Objects.requireNonNull(status); }
    }
}
