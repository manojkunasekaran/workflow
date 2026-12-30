package com.app.api.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RestoreWorkflowVersionResponse {

    private WorkflowDefinitionResponse workflow;
    private Integer restoredFromVersion;
    private boolean published;
    private WorkflowVersionResponse publishedVersion;
    private WorkflowVersionSummaryResponse backupVersion;
}
