package com.app.api.service.mcp;

import com.app.api.context.OrganizationContext;
import com.app.common.constant.TriggerRegistrationStatus;
import com.app.common.entity.TriggerRegistration;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.exception.ValidationException;
import com.app.common.model.mcp.McpToolDescriptor;
import com.app.common.model.trigger.McpTriggerConfig;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.persistence.repository.TriggerRegistrationRepository;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowVersionRepository;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class McpToolCatalogServiceTest {

    @Mock private TriggerRegistrationRepository registrationRepository;
    @Mock private WorkflowDefinitionRepository definitionRepository;
    @Mock private WorkflowVersionRepository versionRepository;

    private McpToolCatalogService service;

    @BeforeEach
    void setUp() {
        service = new McpToolCatalogService(
                registrationRepository,
                definitionRepository,
                versionRepository,
                new WorkflowVersionSnapshotMapper(),
                new McpInputSchemaBuilder());
    }

    @AfterEach
    void tearDown() {
        OrganizationContext.clear();
    }

    @Test
    void resolveGlobalTool_usesPublishedSnapshotRejectsDraftAndHandlesMultiOrgSameToolName() {
        TriggerRegistration regA = TriggerRegistration.builder()
                .id("reg-a")
                .workflowDefinitionId("wf-a")
                .triggerType(TriggerType.MCP)
                .mcpToolName("shared_tool")
                .status(TriggerRegistrationStatus.ACTIVE)
                .build();
        TriggerRegistration regB = TriggerRegistration.builder()
                .id("reg-b")
                .workflowDefinitionId("wf-b")
                .triggerType(TriggerType.MCP)
                .mcpToolName("shared_tool")
                .status(TriggerRegistrationStatus.ACTIVE)
                .build();
        TriggerRegistration regDraft = TriggerRegistration.builder()
                .id("reg-draft")
                .workflowDefinitionId("wf-draft")
                .triggerType(TriggerType.MCP)
                .mcpToolName("draft_only")
                .status(TriggerRegistrationStatus.ACTIVE)
                .build();

        WorkflowDefinition wfA = mcpDef("wf-a", "org-a", "shared_tool", WorkflowStatus.PUBLISHED, 2);
        WorkflowDefinition wfB = mcpDef("wf-b", "org-b", "shared_tool", WorkflowStatus.PUBLISHED, 1);
        WorkflowDefinition wfDraft = mcpDef("wf-draft", "org-a", "draft_only", WorkflowStatus.DRAFT, null);

        WorkflowVersion verA2 = WorkflowVersion.builder()
                .organizationId("org-a")
                .workflowDefinitionId("wf-a")
                .version(2)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .trigger(wfA.getTrigger())
                .build();
        WorkflowVersion verB1 = WorkflowVersion.builder()
                .organizationId("org-b")
                .workflowDefinitionId("wf-b")
                .version(1)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .trigger(wfB.getTrigger())
                .build();

        when(registrationRepository.findByTriggerTypeAndStatus(TriggerType.MCP, TriggerRegistrationStatus.ACTIVE))
                .thenReturn(List.of(regA, regB, regDraft));
        when(definitionRepository.findById("wf-a")).thenReturn(Optional.of(wfA));
        when(definitionRepository.findById("wf-b")).thenReturn(Optional.of(wfB));
        when(definitionRepository.findById("wf-draft")).thenReturn(Optional.of(wfDraft));
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-a", "wf-a", 2))
                .thenReturn(Optional.of(verA2));
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-b", "wf-b", 1))
                .thenReturn(Optional.of(verB1));

        OrganizationContext.setOrganizationId("org-b");
        McpToolCatalogService.ResolvedMcpTool resolvedB = service.resolveGlobalTool("shared_tool");
        assertThat(resolvedB.definition().getOrganizationId()).isEqualTo("org-b");
        assertThat(resolvedB.definition().getPublishedVersion()).isEqualTo(1);

        OrganizationContext.setOrganizationId("org-a");
        assertThrows(ResourceNotFoundException.class, () -> service.resolveGlobalTool("draft_only"));
    }

    @Test
    void listGlobalTools_returnsAllOrgsPublishedToolsEvenWhenOrganizationContextIsSet() {
        TriggerRegistration regA = TriggerRegistration.builder()
                .id("reg-a")
                .workflowDefinitionId("wf-a")
                .triggerType(TriggerType.MCP)
                .mcpToolName("tool_a")
                .status(TriggerRegistrationStatus.ACTIVE)
                .build();
        TriggerRegistration regB = TriggerRegistration.builder()
                .id("reg-b")
                .workflowDefinitionId("wf-b")
                .triggerType(TriggerType.MCP)
                .mcpToolName("tool_b")
                .status(TriggerRegistrationStatus.ACTIVE)
                .build();

        WorkflowDefinition wfA = mcpDef("wf-a", "org-a", "tool_a", WorkflowStatus.PUBLISHED, 1);
        WorkflowDefinition wfB = mcpDef("wf-b", "org-b", "tool_b", WorkflowStatus.PUBLISHED, 1);
        WorkflowVersion verA1 = WorkflowVersion.builder()
                .organizationId("org-a")
                .workflowDefinitionId("wf-a")
                .version(1)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .trigger(wfA.getTrigger())
                .build();
        WorkflowVersion verB1 = WorkflowVersion.builder()
                .organizationId("org-b")
                .workflowDefinitionId("wf-b")
                .version(1)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .trigger(wfB.getTrigger())
                .build();

        when(registrationRepository.findByTriggerTypeAndStatus(TriggerType.MCP, TriggerRegistrationStatus.ACTIVE))
                .thenReturn(List.of(regA, regB));
        when(definitionRepository.findById("wf-a")).thenReturn(Optional.of(wfA));
        when(definitionRepository.findById("wf-b")).thenReturn(Optional.of(wfB));
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-a", "wf-a", 1))
                .thenReturn(Optional.of(verA1));
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-b", "wf-b", 1))
                .thenReturn(Optional.of(verB1));

        OrganizationContext.setOrganizationId("org-b");
        List<McpToolDescriptor> tools = service.listGlobalTools();

        assertThat(tools).extracting(McpToolDescriptor::getName).containsExactlyInAnyOrder("tool_a", "tool_b");
    }

    @Test
    void resolveWorkflowTool_enforcesOrganizationScopeAndDoesNotLeakWorkflowName() {
        WorkflowDefinition wfB = mcpDef("wf-b", "org-b", "tool_b", WorkflowStatus.PUBLISHED, 1);
        wfB.setName("TopSecretOrgBWorkflow");
        WorkflowVersion verB1 = WorkflowVersion.builder()
                .organizationId("org-b")
                .workflowDefinitionId("wf-b")
                .version(1)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .name("TopSecretOrgBWorkflow")
                .trigger(wfB.getTrigger())
                .build();
        TriggerRegistration regB = TriggerRegistration.builder()
                .id("reg-b")
                .workflowDefinitionId("wf-b")
                .triggerType(TriggerType.MCP)
                .mcpToolName("tool_b")
                .status(TriggerRegistrationStatus.ACTIVE)
                .build();

        when(definitionRepository.findById("wf-b")).thenReturn(Optional.of(wfB));
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-b", "wf-b", 1))
                .thenReturn(Optional.of(verB1));

        OrganizationContext.setOrganizationId("org-a");
        assertThrows(ResourceNotFoundException.class, () -> service.resolveWorkflowTool("wf-b", "tool_b"));

        OrganizationContext.setOrganizationId("org-b");
        when(registrationRepository.findByWorkflowDefinitionId("wf-b")).thenReturn(Optional.of(regB));
        McpToolCatalogService.ResolvedMcpTool resolved = service.resolveWorkflowTool("wf-b", "tool_b");
        assertThat(resolved.definition().getOrganizationId()).isEqualTo("org-b");

        verB1.getTrigger().getMcp().setActive(false);
        ValidationException ex = assertThrows(
                ValidationException.class, () -> service.resolveWorkflowTool("wf-b", "tool_b"));
        assertThat(ex.getMessage()).doesNotContain("TopSecretOrgBWorkflow");
    }

    private WorkflowDefinition mcpDef(
            String id, String orgId, String toolName, WorkflowStatus status, Integer publishedVersion) {
        return WorkflowDefinition.builder()
                .id(id)
                .organizationId(orgId)
                .name("MCP " + id)
                .status(status)
                .publishedVersion(publishedVersion)
                .trigger(TriggerConfig.builder()
                        .type(TriggerType.MCP)
                        .mcp(McpTriggerConfig.builder().toolName(toolName).active(true).build())
                        .build())
                .build();
    }
}
