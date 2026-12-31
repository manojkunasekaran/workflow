package com.app.core.service;

import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowExecution;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.exception.ResourceNotFoundException;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowVersionRepository;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Objects;

@Service
@RequiredArgsConstructor
public class PinnedWorkflowDefinitionResolver {

    private final WorkflowDefinitionRepository definitionRepository;
    private final WorkflowVersionRepository workflowVersionRepository;
    private final WorkflowVersionSnapshotMapper snapshotMapper;

    public WorkflowDefinition resolveForExecution(WorkflowExecution execution) {
        Objects.requireNonNull(execution, "WorkflowExecution must not be null");

        String definitionId = execution.getWorkflowDefinitionId();
        String orgId = execution.getOrganizationId();
        boolean hasOrgScope = orgId != null && !orgId.isBlank();
        Integer pinnedVersion = execution.getWorkflowVersion();

        if (pinnedVersion != null) {
            if (pinnedVersion <= 0 || definitionId == null || definitionId.isBlank()) {
                throw new ResourceNotFoundException("WorkflowVersion", definitionId + " v" + pinnedVersion);
            }

            WorkflowVersion version = (hasOrgScope
                    ? workflowVersionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion(
                            orgId, definitionId, pinnedVersion)
                    : workflowVersionRepository.findByWorkflowDefinitionIdAndVersion(
                            definitionId, pinnedVersion))
                    // Restore backups are history, not executable publications. The mapper itself
                    // also serves restore/display operations; enforce the runtime invariant here.
                    .filter(snapshot -> isPublishedPin(snapshot, definitionId, orgId, hasOrgScope, pinnedVersion))
                    .orElseThrow(() -> new ResourceNotFoundException(
                            "WorkflowVersion", definitionId + " v" + pinnedVersion));
            return snapshotMapper.toReadOnlyDefinition(version);
        }

        return (hasOrgScope
                ? definitionRepository.findByIdAndOrganizationId(definitionId, orgId)
                : definitionRepository.findById(definitionId))
                .orElseThrow(() -> new ResourceNotFoundException("WorkflowDefinition", definitionId));
    }

    private static boolean isPublishedPin(WorkflowVersion snapshot, String definitionId,
                                          String orgId, boolean hasOrgScope, Integer pinnedVersion) {
        return WorkflowVersionSnapshotType.PUBLISHED == snapshot.getSnapshotType()
                && Objects.equals(definitionId, snapshot.getWorkflowDefinitionId())
                && Objects.equals(pinnedVersion, snapshot.getVersion())
                && snapshot.getOrganizationId() != null
                && !snapshot.getOrganizationId().isBlank()
                && (!hasOrgScope || Objects.equals(orgId, snapshot.getOrganizationId()));
    }
}
