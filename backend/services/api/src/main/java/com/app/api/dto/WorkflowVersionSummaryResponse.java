package com.app.api.dto;

import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.model.trigger.TriggerType;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class WorkflowVersionSummaryResponse {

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
}
