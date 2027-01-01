package com.app.common.entity;

import com.app.common.constant.CollectionNames;
import com.app.common.enums.WorkflowAuditAction;
import com.app.common.model.audit.WorkflowAuditChange;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
@CompoundIndexes({
        @CompoundIndex(
                name = "org_workflow_timestamp_idx",
                def = "{'organizationId': 1, 'workflowDefinitionId': 1, 'timestamp': -1}"
        ),
        @CompoundIndex(
                name = "org_timestamp_idx",
                def = "{'organizationId': 1, 'timestamp': -1}"
        )
})
@Document(collection = CollectionNames.WORKFLOW_AUDIT_LOGS)
public class WorkflowAuditLog {

    @Id
    private String id;

    private String organizationId;
    private String workflowDefinitionId;
    private String workflowName;
    private WorkflowAuditAction action;
    private String actorUserId;
    private String actorEmail;
    private Integer version;
    private Integer publishedVersion;
    private Integer restoredFromVersion;
    private String summary;
    private List<WorkflowAuditChange> changes;
    private Instant timestamp;
}
