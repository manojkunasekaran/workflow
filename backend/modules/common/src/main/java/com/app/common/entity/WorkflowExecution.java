package com.app.common.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;
import lombok.EqualsAndHashCode;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.app.common.constant.CollectionNames;
import com.app.common.constant.ExecutionType;
import com.app.common.constant.TaskExecutionStatus;
import com.app.common.constant.WorkflowExecutionStatus;
import com.app.common.model.base.Auditable;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.variable.VariableValue;

@Data
@EqualsAndHashCode(callSuper = true)
@Document(collection = CollectionNames.WORKFLOW_EXECUTIONS)
@CompoundIndex(name = "execution_history_org_root_start_id",
        def = "{ 'organizationId': 1, 'targetTaskId': 1, 'startTime': -1, '_id': -1 }", collation = "{ 'locale': 'simple' }")
public class WorkflowExecution extends Auditable {
    @Id
    private String id;

    @Indexed
    private String organizationId;

    private String workflowId;
    private String workflowDefinitionId;
    private Integer workflowVersion;
    private ExecutionType executionType;

    /** Internal immutable worker-routing identity, assigned only at root creation. */
    @JsonIgnore
    private String executionProtocol;
    private WorkflowExecutionStatus status;

    /** How this execution was triggered. Null or MANUAL for legacy executions. */
    private TriggerType triggeredBy;
    private Instant startTime;
    private Instant endTime;
    private List<TaskExecutionSummary> taskExecutionSummaries = new ArrayList<>();

    /**
     * The task the workflow is on right now (running or paused on).
     */
    private String currentTaskId;

    /**
     * If set, this execution is a partial test run that should only execute
     * this specific task (and automatically evaluate/run its ancestors).
     */
    private String targetTaskId;

    /**
     * Resolved next task when known but not started yet (e.g. after wait pause).
     * Null while the current task is still in progress.
     */
    private String nextTaskId;

    /**
     * Trigger inputs provided when the workflow execution was started.
     * Used by VariableResolver to resolve $input.fieldName expressions.
     * Key: input name, Value: typed variable value
     */
    private Map<String, VariableValue> triggerInputs = new HashMap<>();

    /**
     * Outputs from executed tasks, keyed by taskId.
     * Used by conditional tasks to reference previous task results.
     * Example: {"task_1": {"statusCode": 200, "body": {...}}}
     */
    private Map<String, Object> taskOutputs = new ConcurrentHashMap<>();

    @Data
    public static class TaskExecutionSummary {
        private String taskExecutionId;
        private String taskDefinitionId;
        private TaskExecutionStatus status;
    }
}
