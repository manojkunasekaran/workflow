package com.app.api.dto;

import com.app.common.constant.TaskExecutionStatus;
import com.app.common.entity.WorkflowTaskExecution;
import com.app.common.model.task.HumanTaskOutcome;
import com.app.common.model.task.execution.HumanTaskExecutionData;

import java.time.Instant;

/** Closed action acknowledgement; never exposes task payload, title, assignee, errors or configuration. */
public record HumanTaskResponseReceipt(String id, String workflowExecutionId, String workflowDefinitionId,
        String taskDefinitionId, String taskType, TaskExecutionStatus status, Instant startTime, Instant endTime,
        String actionId, HumanTaskOutcome outcome, String respondedBy, Instant respondedAt) {
    public static HumanTaskResponseReceipt from(WorkflowTaskExecution task) {
        if (!(task.getExecutionData() instanceof HumanTaskExecutionData data)
                || !Integer.valueOf(1).equals(data.getResponsePolicyVersion())
                || data.getRespondedBy() == null || !data.getRespondedBy().matches("[0-9a-f]{24}")
                || data.getActionTaken() == null || !data.getActionTaken().matches("[A-Za-z0-9_-]{1,128}")
                || data.getRespondedAt() == null || data.getCurrentOutcome() == null) {
            throw new IllegalStateException("Human approval acknowledgement unavailable.");
        }
        return new HumanTaskResponseReceipt(task.getId(), task.getWorkflowExecutionId(), task.getWorkflowDefinitionId(),
                task.getTaskDefinitionId(), "HUMAN_TASK", task.getStatus(), task.getStartTime(), task.getEndTime(),
                data.getActionTaken(), data.getCurrentOutcome(), data.getRespondedBy(), data.getRespondedAt());
    }
}
