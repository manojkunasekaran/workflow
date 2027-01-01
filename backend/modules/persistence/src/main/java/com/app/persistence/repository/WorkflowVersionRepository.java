package com.app.persistence.repository;

import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowVersionSnapshotType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface WorkflowVersionRepository extends MongoRepository<WorkflowVersion, String> {

    Optional<WorkflowVersion> findByOrganizationIdAndWorkflowDefinitionIdAndVersion(
            String organizationId,
            String workflowDefinitionId,
            Integer version);

    Optional<WorkflowVersion> findByWorkflowDefinitionIdAndVersion(
            String workflowDefinitionId,
            Integer version);

    Optional<WorkflowVersion> findTopByOrganizationIdAndWorkflowDefinitionIdOrderByVersionDesc(
            String organizationId,
            String workflowDefinitionId);

    Optional<WorkflowVersion> findTopByOrganizationIdAndWorkflowDefinitionIdAndSnapshotTypeOrderByVersionDesc(
            String organizationId,
            String workflowDefinitionId,
            WorkflowVersionSnapshotType snapshotType);

    Page<WorkflowVersion> findByOrganizationIdAndWorkflowDefinitionIdOrderByVersionDesc(
            String organizationId,
            String workflowDefinitionId,
            Pageable pageable);

    Page<WorkflowVersion> findByOrganizationIdAndWorkflowDefinitionIdAndSnapshotTypeOrderByVersionDesc(
            String organizationId,
            String workflowDefinitionId,
            WorkflowVersionSnapshotType snapshotType,
            Pageable pageable);

    boolean existsByOrganizationIdAndWorkflowDefinitionId(
            String organizationId,
            String workflowDefinitionId);
}
