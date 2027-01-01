package com.app.api.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PublishWorkflowResponse {

    private WorkflowDefinitionResponse workflow;
    private WorkflowVersionResponse version;
}
