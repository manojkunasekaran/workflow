package com.app.persistence.repository;

import com.app.common.entity.WorkflowAuditLog;
import com.app.common.enums.WorkflowAuditAction;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.time.Instant;

public interface WorkflowAuditLogRepositoryCustom {

    Page<WorkflowAuditLog> searchByOrganizationId(
            String organizationId,
            String workflowDefinitionId,
            WorkflowAuditAction action,
            String actor,
            Instant from,
            Instant to,
            Pageable pageable);
}
