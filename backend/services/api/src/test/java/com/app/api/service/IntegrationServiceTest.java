package com.app.api.service;

import com.app.api.dto.AssignUseCaseRequest;
import com.app.api.dto.IntegrationResponse;
import com.app.api.service.organization.OrganizationAccess;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.enums.WorkflowStatus;
import com.app.common.exception.ResourceNotFoundException;
import com.app.persistence.entity.IntegrationEntity;
import com.app.persistence.entity.IntegrationScope;
import com.app.persistence.entity.IntegrationStatus;
import com.app.persistence.repository.ConnectorManifestRepository;
import com.app.persistence.repository.IntegrationRepository;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class IntegrationServiceTest {

    private static final String ORG_ID = "org-a";

    @Mock
    private IntegrationRepository integrationRepository;
    @Mock
    private OrganizationAccess organizationAccess;
    @Mock
    private ConnectorManifestRepository connectorManifestRepository;
    @Mock
    private WorkflowDefinitionRepository workflowDefinitionRepository;
    @Mock
    private WorkflowAuditService workflowAuditService;

    private IntegrationService service;

    @BeforeEach
    void setUp() {
        lenient().when(organizationAccess.requireOrganizationId()).thenReturn(ORG_ID);
        service = new IntegrationService(
                integrationRepository,
                organizationAccess,
                connectorManifestRepository,
                workflowDefinitionRepository,
                workflowAuditService);
    }

    @Test
    void deleteIntegration_usesOrgScopedQueryAndRecordsAudit() {
        IntegrationEntity entity = IntegrationEntity.builder()
                .organizationId(ORG_ID)
                .status(IntegrationStatus.DRAFT)
                .build();
        entity.setId("int-1");
        WorkflowDefinition ownWorkflow = WorkflowDefinition.builder()
                .id("wf-1")
                .organizationId(ORG_ID)
                .name("Own WF")
                .integrationId("int-1")
                .useCaseTitle("Title")
                .draftVersion(1)
                .status(WorkflowStatus.PUBLISHED)
                .publishedVersion(1)
                .build();

        when(integrationRepository.findByIdAndOrganizationId("int-1", ORG_ID)).thenReturn(Optional.of(entity));
        when(workflowDefinitionRepository.findByIntegrationIdAndOrganizationId("int-1", ORG_ID))
                .thenReturn(List.of(ownWorkflow));
        when(workflowDefinitionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.deleteIntegration("int-1");

        verify(workflowDefinitionRepository, never()).findByIntegrationId(any());
        verify(workflowDefinitionRepository).findByIntegrationIdAndOrganizationId("int-1", ORG_ID);
        assertThat(ownWorkflow.getIntegrationId()).isNull();
        assertThat(ownWorkflow.getDraftVersion()).isEqualTo(2);
        assertThat(ownWorkflow.isHasUnpublishedChanges()).isTrue();
        verify(workflowAuditService).recordIntegrationRemoved(any(), eq(ownWorkflow), eq("int-1"));
        verify(integrationRepository).delete(entity);
    }

    @Test
    void getIntegration_andListSystemIntegration_scopeUseCaseCountToCallerOrg() {
        IntegrationEntity sysEntity = IntegrationEntity.builder()
                .organizationId(null)
                .scope(IntegrationScope.SYSTEM)
                .status(IntegrationStatus.PUBLISHED)
                .build();
        sysEntity.setId("sys-int");
        when(integrationRepository.findByScopeAndStatus(IntegrationScope.SYSTEM, IntegrationStatus.PUBLISHED))
                .thenReturn(List.of(sysEntity));
        when(integrationRepository.findByOrganizationId(ORG_ID)).thenReturn(List.of());
        when(workflowDefinitionRepository.findByIntegrationIdAndOrganizationId("sys-int", ORG_ID))
                .thenReturn(List.of(new WorkflowDefinition(), new WorkflowDefinition()));

        List<IntegrationResponse> responses = service.listIntegrations();

        assertThat(responses).hasSize(1);
        assertThat(responses.get(0).getUseCaseCount()).isEqualTo(2);
        verify(workflowDefinitionRepository, never()).findByIntegrationId(any());
    }

    @Test
    void assignAndRemoveUseCase_recordAuditsAndRejectCrossOrgWith404() {
        IntegrationEntity entity = IntegrationEntity.builder()
                .organizationId(ORG_ID)
                .status(IntegrationStatus.DRAFT)
                .build();
        entity.setId("int-1");
        WorkflowDefinition wf = WorkflowDefinition.builder()
                .id("wf-1")
                .organizationId(ORG_ID)
                .name("WF")
                .draftVersion(1)
                .status(WorkflowStatus.DRAFT)
                .build();

        when(integrationRepository.findByIdAndOrganizationId("int-1", ORG_ID)).thenReturn(Optional.of(entity));
        when(workflowDefinitionRepository.findByIdAndOrganizationId("wf-1", ORG_ID)).thenReturn(Optional.of(wf));
        when(workflowDefinitionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(workflowDefinitionRepository.findByIntegrationIdAndOrganizationId("int-1", ORG_ID)).thenReturn(List.of(wf));

        AssignUseCaseRequest req = new AssignUseCaseRequest();
        req.setWorkflowId("wf-1");
        req.setUseCaseTitle("Sync Orders");

        IntegrationResponse resp = service.assignUseCase("int-1", req);
        assertThat(resp.getUseCaseCount()).isEqualTo(1);
        assertThat(wf.getDraftVersion()).isEqualTo(2);
        verify(workflowAuditService).recordIntegrationAssigned(any(), eq(wf));

        service.removeUseCase("int-1", "wf-1");
        assertThat(wf.getIntegrationId()).isNull();
        assertThat(wf.getDraftVersion()).isEqualTo(3);
        verify(workflowAuditService).recordIntegrationRemoved(any(), eq(wf), eq("int-1"));

        when(integrationRepository.findByIdAndOrganizationId("foreign-int", ORG_ID)).thenReturn(Optional.empty());
        assertThrows(ResourceNotFoundException.class, () -> service.assignUseCase("foreign-int", req));
        assertThrows(ResourceNotFoundException.class, () -> service.removeUseCase("foreign-int", "wf-1"));
        assertThrows(ResourceNotFoundException.class, () -> service.deleteIntegration("foreign-int"));
    }

    @Test
    void assignUseCase_conflictDoesNotWriteAudit() {
        IntegrationEntity entity = IntegrationEntity.builder().organizationId(ORG_ID).build();
        entity.setId("int-1");
        WorkflowDefinition wf = WorkflowDefinition.builder()
                .id("wf-1")
                .organizationId(ORG_ID)
                .integrationId("other-int")
                .build();
        when(integrationRepository.findByIdAndOrganizationId("int-1", ORG_ID)).thenReturn(Optional.of(entity));
        when(workflowDefinitionRepository.findByIdAndOrganizationId("wf-1", ORG_ID)).thenReturn(Optional.of(wf));

        AssignUseCaseRequest req = new AssignUseCaseRequest();
        req.setWorkflowId("wf-1");

        assertThrows(IllegalArgumentException.class, () -> service.assignUseCase("int-1", req));
        verifyNoInteractions(workflowAuditService);
    }
}
