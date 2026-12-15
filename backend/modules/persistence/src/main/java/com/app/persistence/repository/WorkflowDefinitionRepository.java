package com.app.persistence.repository;

import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;

import com.app.common.entity.WorkflowDefinition;

@Repository
public interface WorkflowDefinitionRepository extends MongoRepository<WorkflowDefinition, String> {
    java.util.List<WorkflowDefinition> findByIntegrationId(String integrationId);

    java.util.List<WorkflowDefinition> findByIntegrationIdAndOrganizationId(String integrationId, String organizationId);

    java.util.List<WorkflowDefinition> findByOrganizationId(String organizationId);

    long countByOrganizationId(String organizationId);

    java.util.Optional<WorkflowDefinition> findByIdAndOrganizationId(String id, String organizationId);
}
