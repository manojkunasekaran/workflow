package com.app.api.dto;

import com.app.common.enums.WorkflowAuditAction;
import com.app.common.model.audit.WorkflowAuditChange;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class WorkflowAuditLogResponse {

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
