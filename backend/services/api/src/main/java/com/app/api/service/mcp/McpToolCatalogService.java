package com.app.api.service.mcp;

import com.app.api.context.OrganizationContext;
import com.app.common.constant.TriggerRegistrationStatus;
import com.app.common.entity.TriggerRegistration;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.enums.WorkflowStatus;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.exception.ValidationException;
import com.app.common.model.mcp.McpToolDescriptor;
import com.app.common.model.trigger.McpTriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.persistence.repository.TriggerRegistrationRepository;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowVersionRepository;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class McpToolCatalogService {

    private final TriggerRegistrationRepository registrationRepository;
    private final WorkflowDefinitionRepository definitionRepository;
    private final WorkflowVersionRepository versionRepository;
    private final WorkflowVersionSnapshotMapper snapshotMapper;
    private final McpInputSchemaBuilder inputSchemaBuilder;

    public List<McpToolDescriptor> listGlobalTools() {
        List<McpToolDescriptor> tools = new ArrayList<>();
        List<TriggerRegistration> registrations = registrationRepository.findByTriggerTypeAndStatus(
                TriggerType.MCP, TriggerRegistrationStatus.ACTIVE);

        for (TriggerRegistration registration : registrations) {
            toDescriptor(registration, null).ifPresent(tools::add);
        }
        return tools;
    }

    public List<McpToolDescriptor> listWorkflowTools(String workflowId) {
        TriggerRegistration registration = registrationRepository.findByWorkflowDefinitionId(workflowId)
                .filter(reg -> reg.getTriggerType() == TriggerType.MCP)
                .filter(reg -> reg.getStatus() == TriggerRegistrationStatus.ACTIVE)
                .orElseThrow(() -> new ResourceNotFoundException("MCP trigger", workflowId));

        return toDescriptor(registration, OrganizationContext.getOrganizationId())
                .map(List::of)
                .orElse(List.of());
    }

    public ResolvedMcpTool resolveGlobalTool(String toolName) {
        List<TriggerRegistration> activeRegistrations = registrationRepository.findByTriggerTypeAndStatus(
                TriggerType.MCP, TriggerRegistrationStatus.ACTIVE);
        String callerOrgId = OrganizationContext.getOrganizationId();

        ResolvedMcpTool fallback = null;
        for (TriggerRegistration registration : activeRegistrations) {
            if (!toolName.equals(registration.getMcpToolName())) {
                continue;
            }
            Optional<WorkflowDefinition> defOpt = resolvePublishedOrLegacyDefinition(registration.getWorkflowDefinitionId());
            if (defOpt.isEmpty()) {
                continue;
            }
            WorkflowDefinition definition = defOpt.get();
            if (!isMcpActiveAndMatching(definition, toolName)) {
                continue;
            }
            if (callerOrgId != null && !callerOrgId.isBlank()) {
                if (callerOrgId.equals(definition.getOrganizationId())) {
                    return new ResolvedMcpTool(definition, registration);
                }
                continue;
            }
            if (fallback == null) {
                fallback = new ResolvedMcpTool(definition, registration);
            }
        }

        if (fallback != null) {
            return fallback;
        }
        throw new ResourceNotFoundException("MCP tool", toolName);
    }

    public ResolvedMcpTool resolveWorkflowTool(String workflowId, String toolName) {
        WorkflowDefinition definition = resolvePublishedOrLegacyDefinition(workflowId)
                .orElseThrow(() -> new ResourceNotFoundException("WorkflowDefinition", workflowId));

        String callerOrgId = OrganizationContext.getOrganizationId();
        if (callerOrgId != null && !callerOrgId.isBlank()
                && !callerOrgId.equals(definition.getOrganizationId())) {
            throw new ResourceNotFoundException("WorkflowDefinition", workflowId);
        }

        validateMcpActive(definition, toolName);

        TriggerRegistration registration = registrationRepository.findByWorkflowDefinitionId(workflowId)
                .orElseThrow(() -> new ResourceNotFoundException("MCP trigger", workflowId));

        return new ResolvedMcpTool(definition, registration);
    }

    private Optional<McpToolDescriptor> toDescriptor(TriggerRegistration registration, String callerOrgId) {
        return resolvePublishedOrLegacyDefinition(registration.getWorkflowDefinitionId())
                .filter(definition -> callerOrgId == null || callerOrgId.isBlank()
                        || callerOrgId.equals(definition.getOrganizationId()))
                .flatMap(definition -> {
                    if (definition.getTrigger() == null
                            || definition.getTrigger().getType() != TriggerType.MCP
                            || definition.getTrigger().getMcp() == null) {
                        return Optional.empty();
                    }
                    McpTriggerConfig mcp = definition.getTrigger().getMcp();
                    if (!mcp.isActive() || mcp.getToolName() == null || mcp.getToolName().isBlank()) {
                        return Optional.empty();
                    }
                    return Optional.of(new McpToolDescriptor(
                            mcp.getToolName(),
                            mcp.getDescription(),
                            inputSchemaBuilder.buildSchema(definition.getInputs())));
                });
    }

    private Optional<WorkflowDefinition> resolvePublishedOrLegacyDefinition(String workflowDefinitionId) {
        Optional<WorkflowDefinition> draftOpt = definitionRepository.findById(workflowDefinitionId);
        if (draftOpt.isEmpty()) {
            return Optional.empty();
        }
        WorkflowDefinition draft = draftOpt.get();
        if (draft.getStatus() == WorkflowStatus.DRAFT) {
            return Optional.empty();
        }
        if (draft.getStatus() == WorkflowStatus.PUBLISHED) {
            if (draft.getPublishedVersion() == null) {
                return Optional.empty();
            }
            return versionRepository
                    .findByOrganizationIdAndWorkflowDefinitionIdAndVersion(
                            draft.getOrganizationId(), draft.getId(), draft.getPublishedVersion())
                    .map(snapshotMapper::toReadOnlyDefinition);
        }
        return Optional.of(draft);
    }

    private boolean isMcpActiveAndMatching(WorkflowDefinition definition, String toolName) {
        if (definition.getTrigger() == null || definition.getTrigger().getType() != TriggerType.MCP) {
            return false;
        }
        McpTriggerConfig mcp = definition.getTrigger().getMcp();
        return mcp != null && mcp.isActive() && toolName.equals(mcp.getToolName());
    }

    private void validateMcpActive(WorkflowDefinition definition, String toolName) {
        if (definition.getTrigger() == null || definition.getTrigger().getType() != TriggerType.MCP) {
            throw new ValidationException("Workflow does not have an MCP trigger configured");
        }
        McpTriggerConfig mcp = definition.getTrigger().getMcp();
        if (mcp == null || !mcp.isActive()) {
            throw new ValidationException("MCP trigger is disabled for workflow");
        }
        if (!toolName.equals(mcp.getToolName())) {
            throw new ResourceNotFoundException("MCP tool", toolName);
        }
    }

    public record ResolvedMcpTool(WorkflowDefinition definition, TriggerRegistration registration) {
    }
}
