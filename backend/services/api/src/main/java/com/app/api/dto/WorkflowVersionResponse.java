package com.app.api.dto;

import com.app.common.entity.WorkflowDefinition;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.variable.VariableValue;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.List;
import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class WorkflowVersionResponse {

    private String id;
    private String workflowDefinitionId;
    private Integer version;
    private WorkflowVersionSnapshotType snapshotType;
    private String name;
    private int taskCount;
    private TriggerType triggerType;
    private Instant publishedAt;
    private String publishedBy;
    private String publishedByEmail;
    private String changeNote;
    private Integer restoredFromVersion;

    private List<WorkflowTask> tasks;
    private WorkflowDefinitionResponse.TriggerConfigResponse trigger;
    private Map<String, WorkflowDefinition.NodePosition> layout;
    private Map<String, VariableValue> variables;
    private List<WorkflowDefinition.WorkflowInput> inputs;
    private String integrationId;
    private String useCaseTitle;
    private String useCaseDescription;
}
