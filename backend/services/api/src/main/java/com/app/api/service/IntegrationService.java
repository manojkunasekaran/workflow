package com.app.api.service;

import com.app.api.dto.AssignUseCaseRequest;
import com.app.api.service.organization.OrganizationAccess;
import com.app.api.service.organization.OrganizationAdminAccess;
import com.app.api.service.auth.PlatformAdminAccess;
import com.app.common.connector.ConnectorManifest;
import com.app.persistence.connector.ConnectorRegistry;
import com.app.api.dto.CreateIntegrationRequest;
import com.app.api.dto.IntegrationResponse;
import com.app.api.dto.UpdateIntegrationRequest;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.enums.WorkflowStatus;
import com.app.persistence.entity.IntegrationEntity;
import com.app.persistence.entity.IntegrationScope;
import com.app.persistence.entity.IntegrationStatus;
import com.app.persistence.repository.IntegrationRepository;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import lombok.RequiredArgsConstructor;
import com.app.common.exception.ResourceNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class IntegrationService {

    private final IntegrationRepository integrationRepository;
    private final OrganizationAccess organizationAccess;
    private final ConnectorRegistry connectorRegistry;
    private final OrganizationAdminAccess orgAdminAccess;
    private final PlatformAdminAccess platformAdminAccess;
    private final WorkflowDefinitionRepository workflowDefinitionRepository;
    private final WorkflowAuditService workflowAuditService;

    @Transactional
    public IntegrationResponse createIntegration(CreateIntegrationRequest request) {
        orgAdminAccess.requireOrgAdmin();
        IntegrationScope scope = request.getScope() != null ? request.getScope() : IntegrationScope.USER;
        if (scope == IntegrationScope.SYSTEM) {
            platformAdminAccess.requirePlatformAdmin();
        }
        String organizationId = organizationAccess.requireOrganizationId();
        validateConnectors(request.getSourceConnectorId(), request.getDestinationConnectorId(),
                scope, organizationId);

        IntegrationEntity entity = IntegrationEntity.builder()
                .name(request.getName())
                .description(request.getDescription())
                .sourceConnectorId(request.getSourceConnectorId())
                .destinationConnectorId(request.getDestinationConnectorId())
                .scope(scope)
                .status(IntegrationStatus.DRAFT)
                .organizationId(organizationId)
                .tags(request.getTags())
                .build();

        IntegrationEntity saved = integrationRepository.save(entity);
        return toResponse(saved);
    }

    public IntegrationResponse getIntegration(String id) {
        String organizationId = organizationAccess.requireOrganizationId();
        IntegrationEntity entity = integrationRepository.findByIdAndOrganizationId(id, organizationId)
                .or(() -> integrationRepository.findByIdAndScopeAndStatus(id, IntegrationScope.SYSTEM, IntegrationStatus.PUBLISHED)
                        .filter(this::hasPublicConnectors))
                .orElseThrow(() -> new ResourceNotFoundException("Integration", id));
        return toResponse(entity);
    }

    public List<IntegrationResponse> listIntegrations() {
        String organizationId = organizationAccess.requireOrganizationId();
        List<IntegrationEntity> systemPublished = integrationRepository.findByScopeAndStatus(
                IntegrationScope.SYSTEM, IntegrationStatus.PUBLISHED);
        List<IntegrationEntity> orgIntegrationsAll = integrationRepository.findByOrganizationId(organizationId);

        Set<String> seen = new HashSet<>();
        List<IntegrationEntity> combined = new ArrayList<>();

        for (IntegrationEntity entity : systemPublished) {
            if (hasPublicConnectors(entity) && seen.add(entity.getId())) {
                combined.add(entity);
            }
        }
        for (IntegrationEntity entity : orgIntegrationsAll) {
            if (seen.add(entity.getId())) {
                combined.add(entity);
            }
        }

        return combined.stream().map(this::toResponse).collect(Collectors.toList());
    }

    @Transactional
    public IntegrationResponse updateIntegration(String id, UpdateIntegrationRequest request) {
        IntegrationEntity entity = requireWritableIntegration(id);

        if (request.getName() != null) {
            entity.setName(request.getName());
        }
        if (request.getDescription() != null) {
            entity.setDescription(request.getDescription());
        }
        if (request.getTags() != null) {
            entity.setTags(request.getTags());
        }

        IntegrationEntity saved = integrationRepository.save(entity);
        return toResponse(saved);
    }

    @Transactional
    public void publishIntegration(String id) {
        IntegrationEntity entity = requireWritableIntegration(id);
        if (entity.getStatus() != IntegrationStatus.DRAFT) {
            throw new IllegalArgumentException("Only DRAFT integrations can be published");
        }
        validateConnectors(entity.getSourceConnectorId(), entity.getDestinationConnectorId(),
                entity.getScope(), organizationAccess.requireOrganizationId());
        entity.setStatus(IntegrationStatus.PUBLISHED);
        integrationRepository.save(entity);
    }

    @Transactional
    public void deprecateIntegration(String id) {
        IntegrationEntity entity = requireWritableIntegration(id);
        entity.setStatus(IntegrationStatus.DEPRECATED);
        integrationRepository.save(entity);
    }

    @Transactional
    public void deleteIntegration(String id) {
        IntegrationEntity entity = requireWritableIntegration(id);
        if (entity.getStatus() == IntegrationStatus.PUBLISHED || entity.getStatus() == IntegrationStatus.DEPRECATED) {
            throw new IllegalArgumentException("Only DRAFT integrations can be deleted");
        }

        String organizationId = organizationAccess.requireOrganizationId();
        List<WorkflowDefinition> workflows = workflowDefinitionRepository
                .findByIntegrationIdAndOrganizationId(id, organizationId);
        for (WorkflowDefinition workflow : workflows) {
            WorkflowDefinition before = copyForAudit(workflow);
            workflow.setIntegrationId(null);
            workflow.setUseCaseTitle(null);
            workflow.setUseCaseDescription(null);
            markDraftModified(workflow);
            WorkflowDefinition saved = workflowDefinitionRepository.save(workflow);
            workflowAuditService.recordIntegrationRemoved(before, saved, id);
        }

        integrationRepository.delete(entity);
    }

    @Transactional
    public IntegrationResponse assignUseCase(String integrationId, AssignUseCaseRequest request) {
        IntegrationEntity integration = requireWritableIntegration(integrationId);

        WorkflowDefinition workflow = workflowDefinitionRepository.findByIdAndOrganizationId(
                        request.getWorkflowId(), organizationAccess.requireOrganizationId())
                .orElseThrow(() -> new ResourceNotFoundException("Workflow", request.getWorkflowId()));

        if (workflow.getIntegrationId() != null && !workflow.getIntegrationId().equals(integrationId)) {
            throw new IllegalArgumentException("Workflow is already assigned to another integration");
        }

        WorkflowDefinition before = copyForAudit(workflow);
        boolean changed = !Objects.equals(workflow.getIntegrationId(), integrationId)
                || !Objects.equals(workflow.getUseCaseTitle(), request.getUseCaseTitle())
                || !Objects.equals(workflow.getUseCaseDescription(), request.getUseCaseDescription());

        workflow.setIntegrationId(integrationId);
        workflow.setUseCaseTitle(request.getUseCaseTitle());
        workflow.setUseCaseDescription(request.getUseCaseDescription());
        if (changed) {
            markDraftModified(workflow);
        }
        WorkflowDefinition saved = workflowDefinitionRepository.save(workflow);
        workflowAuditService.recordIntegrationAssigned(before, saved);

        return toResponse(integration);
    }

    @Transactional
    public void removeUseCase(String integrationId, String workflowId) {
        requireWritableIntegration(integrationId);

        WorkflowDefinition workflow = workflowDefinitionRepository.findByIdAndOrganizationId(
                        workflowId, organizationAccess.requireOrganizationId())
                .orElseThrow(() -> new ResourceNotFoundException("Workflow", workflowId));

        if (!integrationId.equals(workflow.getIntegrationId())) {
            throw new IllegalArgumentException("Workflow is not assigned to this integration");
        }

        WorkflowDefinition before = copyForAudit(workflow);
        workflow.setIntegrationId(null);
        workflow.setUseCaseTitle(null);
        workflow.setUseCaseDescription(null);
        markDraftModified(workflow);
        WorkflowDefinition saved = workflowDefinitionRepository.save(workflow);
        workflowAuditService.recordIntegrationRemoved(before, saved, integrationId);
    }

    private void markDraftModified(WorkflowDefinition workflow) {
        int currentDraft = workflow.getDraftVersion() != null ? workflow.getDraftVersion() : 0;
        workflow.setDraftVersion(currentDraft + 1);
        if (workflow.getStatus() == null) {
            workflow.setStatus(WorkflowStatus.DRAFT);
        }
        workflow.setHasUnpublishedChanges(true);
    }

    private WorkflowDefinition copyForAudit(WorkflowDefinition source) {
        WorkflowDefinition copy = new WorkflowDefinition();
        copy.setId(source.getId());
        copy.setOrganizationId(source.getOrganizationId());
        copy.setName(source.getName());
        copy.setTasks(source.getTasks());
        copy.setTrigger(source.getTrigger());
        copy.setLayout(source.getLayout());
        copy.setVariables(source.getVariables());
        copy.setInputs(source.getInputs());
        copy.setIntegrationId(source.getIntegrationId());
        copy.setUseCaseTitle(source.getUseCaseTitle());
        copy.setUseCaseDescription(source.getUseCaseDescription());
        copy.setDraftVersion(source.getDraftVersion());
        copy.setPublishedVersion(source.getPublishedVersion());
        copy.setStatus(source.getStatus());
        copy.setHasUnpublishedChanges(source.isHasUnpublishedChanges());
        return copy;
    }

    private IntegrationEntity requireWritableIntegration(String id) {
        orgAdminAccess.requireOrgAdmin();
        IntegrationEntity entity = integrationRepository.findByIdAndOrganizationId(id, organizationAccess.requireOrganizationId())
                .orElseThrow(() -> new ResourceNotFoundException("Integration", id));
        if (entity.getScope() == IntegrationScope.SYSTEM) {
            platformAdminAccess.requirePlatformAdmin();
        }
        return entity;
    }

    private boolean hasPublicConnectors(IntegrationEntity entity) {
        // Historical SYSTEM rows could be created with tenant-private connector IDs. Do not
        // disclose those records globally until an administrator has repaired their references.
        return entity.getSourceConnectorId() != null && entity.getDestinationConnectorId() != null
                && connectorRegistry.findById(entity.getSourceConnectorId(), null).isPresent()
                && connectorRegistry.findById(entity.getDestinationConnectorId(), null).isPresent();
    }

    private void validateConnectors(String sourceId, String destinationId, IntegrationScope scope, String organizationId) {
        // Global integrations must not depend on tenant-private (or shadowing) connectors.
        String connectorOrgId = scope == IntegrationScope.SYSTEM ? null : organizationId;
        connectorRegistry.findById(sourceId, connectorOrgId)
                .orElseThrow(() -> new ResourceNotFoundException("ConnectorManifest", sourceId));
        connectorRegistry.findById(destinationId, connectorOrgId)
                .orElseThrow(() -> new ResourceNotFoundException("ConnectorManifest", destinationId));
    }

    private IntegrationResponse toResponse(IntegrationEntity entity) {
        String organizationId = organizationAccess.requireOrganizationId();
        String connectorOrgId = entity.getScope() == IntegrationScope.SYSTEM ? null : organizationId;
        ConnectorManifest source = entity.getSourceConnectorId() == null ? null :
                connectorRegistry.findById(entity.getSourceConnectorId(), connectorOrgId).orElse(null);
        ConnectorManifest destination = entity.getDestinationConnectorId() == null ? null :
                connectorRegistry.findById(entity.getDestinationConnectorId(), connectorOrgId).orElse(null);

        List<WorkflowDefinition> workflows = workflowDefinitionRepository.findByIntegrationIdAndOrganizationId(
                entity.getId(), organizationAccess.requireOrganizationId());
        int useCaseCount = workflows != null ? workflows.size() : 0;

        return IntegrationResponse.builder()
                .id(entity.getId())
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .createdBy(entity.getCreatedBy())
                .lastModifiedBy(entity.getLastModifiedBy())
                .name(entity.getName())
                .description(entity.getDescription())
                .sourceConnectorId(entity.getSourceConnectorId())
                .destinationConnectorId(entity.getDestinationConnectorId())
                .scope(entity.getScope())
                .status(entity.getStatus())
                .organizationId(entity.getOrganizationId())
                .ownerId(entity.getOwnerId())
                .tags(entity.getTags())
                .sourceConnectorName(source != null ? source.getDisplayName() : null)
                .sourceConnectorIcon(source != null ? source.getIcon() : null)
                .destinationConnectorName(destination != null ? destination.getDisplayName() : null)
                .destinationConnectorIcon(destination != null ? destination.getIcon() : null)
                .useCaseCount(useCaseCount)
                .build();
    }
}
