package com.app.common.entity;

import com.app.common.constant.CollectionNames;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.model.base.Auditable;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.variable.VariableValue;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;
import java.util.List;
import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode(callSuper = true)
@JsonIgnoreProperties(ignoreUnknown = true)
@CompoundIndex(
        name = "org_workflow_version_unique",
        def = "{'organizationId': 1, 'workflowDefinitionId': 1, 'version': 1}",
        unique = true
)
@Document(collection = CollectionNames.WORKFLOW_VERSIONS)
public class WorkflowVersion extends Auditable {

    @Id
    private String id;

    @Indexed
    private String organizationId;

    @Indexed
    private String workflowDefinitionId;

    private Integer version;
    private WorkflowVersionSnapshotType snapshotType;

    private String name;
    private List<WorkflowTask> tasks;
    private TriggerConfig trigger;
    private Map<String, WorkflowDefinition.NodePosition> layout;
    private Map<String, VariableValue> variables;
    private List<WorkflowDefinition.WorkflowInput> inputs;
    private String integrationId;
    private String useCaseTitle;
    private String useCaseDescription;

    private Instant publishedAt;
    private String publishedBy;
    private String publishedByEmail;
    private String changeNote;
    private Integer restoredFromVersion;
}
