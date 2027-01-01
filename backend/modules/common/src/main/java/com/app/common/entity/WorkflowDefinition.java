package com.app.common.entity;

import lombok.Data;
import lombok.EqualsAndHashCode;
import org.springframework.data.mongodb.core.mapping.Document;

import com.app.common.model.base.Auditable;
import com.app.common.model.variable.VariableType;
import com.app.common.model.variable.VariableValue;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.trigger.TriggerConfig;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import lombok.NoArgsConstructor;
import lombok.AllArgsConstructor;
import lombok.Builder;
import java.util.List;
import java.util.Map;
import com.app.common.constant.CollectionNames;
import com.app.common.enums.WorkflowStatus;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@EqualsAndHashCode(callSuper = true)
@JsonIgnoreProperties(ignoreUnknown = true)
@Document(collection = CollectionNames.WORKFLOW_DEFINITIONS)
public class WorkflowDefinition extends Auditable {
    @Id
    private String id;

    @Indexed
    private String organizationId;

    private String name;
    private List<WorkflowTask> tasks;

    /**
     * Trigger configuration: determines how and when this workflow is started.
     * Defaults to MANUAL if null.
     */
    private TriggerConfig trigger;

    /**
     * UI-only canvas layout: maps a taskId to its node position on the studio
     * canvas. Purely presentational — the workflow engine ignores this field.
     * Key: taskId, Value: node position.
     */
    private Map<String, NodePosition> layout;

    /**
     * Workflow-level variables that can be referenced via $variables.variableName.
     * Key: variable name, Value: typed variable with default value.
     */
    private Map<String, VariableValue> variables;

    /**
     * Schema defining expected trigger inputs for this workflow.
     * Used for validation and UI auto-generation.
     */
    private List<WorkflowInput> inputs;

    private String integrationId;
    private String useCaseTitle;
    private String useCaseDescription;

    private Integer draftVersion;
    private Integer publishedVersion;
    private WorkflowStatus status;
    private boolean hasUnpublishedChanges;

    /**
     * Defines an expected input parameter for the workflow.
     */
    @Data
    public static class WorkflowInput {
        private String name;
        private VariableType type;
        private String description;
        private boolean required;
        private Object defaultValue;
    }

    /**
     * Canvas coordinates for a task node in the studio UI.
     */
    @Data
    public static class NodePosition {
        private double x;
        private double y;
        /** Studio-only display label; engine ignores. */
        private String displayName;
        /**
         * Studio-only Loop Done wire ({@code ""} = explicitly unwired).
         * Mirrors {@code ITERATOR_TASK.doneNextTaskId} so canvas routing survives API round-trips.
         */
        private String studioDoneWire;
        /**
         * Studio-only branch-path successor (off-spine MAIN_OUT → MAIN_IN).
         * Persists nested branch chains across save/load.
         */
        private String studioChainOut;
    }
}
