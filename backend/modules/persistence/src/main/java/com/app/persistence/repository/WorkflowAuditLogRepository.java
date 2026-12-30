package com.app.persistence.repository;

import com.app.common.entity.WorkflowAuditLog;
import com.app.common.enums.WorkflowAuditAction;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface WorkflowAuditLogRepository
        extends MongoRepository<WorkflowAuditLog, String>, WorkflowAuditLogRepositoryCustom {

    Page<WorkflowAuditLog> findByOrganizationIdAndWorkflowDefinitionIdOrderByTimestampDesc(
            String organizationId,
            String workflowDefinitionId,
            Pageable pageable);

    Page<WorkflowAuditLog> findByOrganizationIdAndWorkflowDefinitionIdAndActionOrderByTimestampDesc(
            String organizationId,
            String workflowDefinitionId,
            WorkflowAuditAction action,
            Pageable pageable);

    Page<WorkflowAuditLog> findByOrganizationIdOrderByTimestampDesc(
            String organizationId,
            Pageable pageable);

    boolean existsByOrganizationIdAndWorkflowDefinitionId(
            String organizationId,
            String workflowDefinitionId);
}
