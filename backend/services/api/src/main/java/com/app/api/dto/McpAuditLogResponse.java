package com.app.api.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class McpAuditLogResponse {

    private String id;
    private String registrationId;
    private String workflowDefinitionId;
    private String endpoint;
    private String toolName;
    private boolean authSuccess;
    private boolean success;
    private String error;
    private String executionId;
    private Instant timestamp;
    private Long durationMs;
}
