package com.app.api.service.mcp;

import com.app.api.context.OrganizationContext;
import com.app.api.dto.McpAuditLogResponse;
import com.app.api.dto.WorkflowDtoMapper;
import com.app.api.service.organization.OrganizationAccess;
import com.app.api.util.PaginationUtils;
import com.app.common.entity.TriggerMcpLog;
import com.app.persistence.repository.TriggerMcpLogRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class McpAuditService {

    private static final Set<String> ALLOWED_MCP_LOG_SORT_FIELDS = Set.of(
            "timestamp", "durationMs", "toolName", "success", "authSuccess", "_id");

    private final TriggerMcpLogRepository logRepository;
    private final OrganizationAccess organizationAccess;

    public void logAuthFailure(String endpoint, String error, long startMs) {
        logAuthFailure(OrganizationContext.getOrganizationId(), endpoint, error, startMs);
    }

    public void logAuthFailure(String organizationId, String endpoint, String error, long startMs) {
        save(TriggerMcpLog.builder()
                .organizationId(organizationId)
                .endpoint(endpoint)
                .authSuccess(false)
                .success(false)
                .error(error)
                .timestamp(Instant.now())
                .durationMs(System.currentTimeMillis() - startMs)
                .build());
    }

    public void logRequest(
            String endpoint,
            String registrationId,
            String workflowDefinitionId,
            String toolName,
            boolean success,
            String error,
            String executionId,
            long startMs) {
        logRequest(
                OrganizationContext.getOrganizationId(),
                endpoint,
                registrationId,
                workflowDefinitionId,
                toolName,
                success,
                error,
                executionId,
                startMs);
    }

    public void logRequest(
            String organizationId,
            String endpoint,
            String registrationId,
            String workflowDefinitionId,
            String toolName,
            boolean success,
            String error,
            String executionId,
            long startMs) {
        save(TriggerMcpLog.builder()
                .organizationId(organizationId)
                .endpoint(endpoint)
                .registrationId(registrationId)
                .workflowDefinitionId(workflowDefinitionId)
                .toolName(toolName)
                .authSuccess(true)
                .success(success)
                .error(error)
                .executionId(executionId)
                .timestamp(Instant.now())
                .durationMs(System.currentTimeMillis() - startMs)
                .build());
    }

    public Page<McpAuditLogResponse> getLogs(Pageable pageable) {
        String organizationId = organizationAccess.requireOrganizationId();
        Pageable clamped = PaginationUtils.clamp(
                pageable, ALLOWED_MCP_LOG_SORT_FIELDS, Sort.by(Sort.Direction.DESC, "timestamp"));
        return logRepository.findByOrganizationIdOrderByTimestampDesc(organizationId, clamped)
                .map(WorkflowDtoMapper::toMcpAuditResponse);
    }

    private void save(TriggerMcpLog entry) {
        if (entry.getId() == null) {
            entry.setId(UUID.randomUUID().toString());
        }
        logRepository.save(entry);
    }
}
