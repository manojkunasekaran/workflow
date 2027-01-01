package com.app.api.service;

import com.app.api.dto.AssignUseCaseRequest;
import com.app.api.dto.CreateIntegrationRequest;
import com.app.api.dto.UpdateIntegrationRequest;
import com.app.api.context.AuthContext;
import com.app.api.context.OrganizationContext;
import com.app.api.service.auth.PlatformAdminAccess;
import com.app.api.service.organization.OrganizationAdminAccess;
import com.app.common.auth.OrganizationRole;
import com.app.common.entity.OrganizationMembership;
import com.app.common.connector.ConnectorManifest;
import com.app.common.exception.AccessDeniedException;
import com.app.persistence.connector.ConnectorRegistry;
import com.app.persistence.repository.OrganizationMembershipRepository;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import com.app.api.dto.IntegrationResponse;
import com.app.api.service.organization.OrganizationAccess;
import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.exception.WorkflowSourceWriterUnavailableException;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.enums.WorkflowStatus;
import com.app.common.exception.ResourceNotFoundException;
import com.app.persistence.entity.IntegrationEntity;
import com.app.persistence.entity.IntegrationScope;
import com.app.persistence.entity.IntegrationStatus;
import com.app.persistence.repository.IntegrationRepository;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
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
    private ConnectorRegistry connectorRegistry;
    @Mock
    private OrganizationMembershipRepository membershipRepository;
    @Mock
    private WorkflowDefinitionRepository workflowDefinitionRepository;
    @Mock
    private WorkflowAuditService workflowAuditService;

    private IntegrationService service;
    private final WorkflowApiProperties sourceProperties = new WorkflowApiProperties();
    private final ObjectId actorId = new ObjectId();

    @BeforeEach
    void setUp() {
        lenient().when(organizationAccess.requireOrganizationId()).thenReturn(ORG_ID);
        AuthContext.set(actorId, "session", true);
        OrganizationContext.setOrganizationId(ORG_ID);
        service = new IntegrationService(
                integrationRepository,
                organizationAccess,
                connectorRegistry,
                new OrganizationAdminAccess(membershipRepository),
                new PlatformAdminAccess(),
                workflowDefinitionRepository,
                workflowAuditService, new WorkflowSourceWriteGuard(sourceProperties));
    }

    @Test
    void durableRequiredBlocksIntegrationAndWorkflowMetadataWritesBeforeEffects() {
        sourceProperties.setSourceWriterMode(WorkflowApiProperties.SourceWriterMode.DURABLE_REQUIRED);
        assertThrows(WorkflowSourceWriterUnavailableException.class, () -> service.createIntegration(null));
        assertThrows(WorkflowSourceWriterUnavailableException.class, () -> service.updateIntegration("integration", null));
        assertThrows(WorkflowSourceWriterUnavailableException.class, () -> service.publishIntegration("integration"));
        assertThrows(WorkflowSourceWriterUnavailableException.class, () -> service.deprecateIntegration("integration"));
        assertThrows(WorkflowSourceWriterUnavailableException.class, () -> service.deleteIntegration("integration"));
        assertThrows(WorkflowSourceWriterUnavailableException.class, () -> service.assignUseCase("integration", null));
        assertThrows(WorkflowSourceWriterUnavailableException.class, () -> service.removeUseCase("integration", "wf"));
        verifyNoInteractions(integrationRepository, workflowDefinitionRepository, workflowAuditService);
    }

    @AfterEach
    void clearContext() {
        AuthContext.clear();
        OrganizationContext.clear();
    }

    private void asOrgRole(OrganizationRole role) {
        AuthContext.set(actorId, "session", false);
        OrganizationMembership membership = new OrganizationMembership();
        membership.setRole(role);
        when(membershipRepository.findByUserIdAndOrganizationId(actorId, ORG_ID))
                .thenReturn(Optional.of(membership));
    }

    private CreateIntegrationRequest createRequest(IntegrationScope scope) {
        return CreateIntegrationRequest.builder().name("Sync").sourceConnectorId("source")
                .destinationConnectorId("destination").scope(scope).build();
    }

    @Test
    void memberCannotMutateAnyIntegration() {
        asOrgRole(OrganizationRole.MEMBER);
        assertThrows(AccessDeniedException.class, () -> service.createIntegration(createRequest(IntegrationScope.USER)));
        assertThrows(AccessDeniedException.class, () -> service.updateIntegration("id", new UpdateIntegrationRequest()));
        assertThrows(AccessDeniedException.class, () -> service.publishIntegration("id"));
        assertThrows(AccessDeniedException.class, () -> service.deprecateIntegration("id"));
        assertThrows(AccessDeniedException.class, () -> service.deleteIntegration("id"));
        assertThrows(AccessDeniedException.class, () -> service.assignUseCase("id", new AssignUseCaseRequest()));
        assertThrows(AccessDeniedException.class, () -> service.removeUseCase("id", "wf"));
        verifyNoInteractions(integrationRepository, connectorRegistry, workflowDefinitionRepository, workflowAuditService);
    }

    @Test
    void orgAdminCanCreateUserIntegrationUsingScopedConnectorLookup() {
        asOrgRole(OrganizationRole.ORGANIZATION_ADMIN);
        ConnectorManifest source = new ConnectorManifest();
        source.setDisplayName("Tenant source");
        when(connectorRegistry.findById("source", ORG_ID)).thenReturn(Optional.of(source));
        when(connectorRegistry.findById("destination", ORG_ID)).thenReturn(Optional.of(new ConnectorManifest()));
        when(integrationRepository.save(any())).thenAnswer(inv -> {
            IntegrationEntity saved = inv.getArgument(0);
            saved.setId("int");
            return saved;
        });

        IntegrationResponse result = service.createIntegration(createRequest(IntegrationScope.USER));

        assertThat(result.getOrganizationId()).isEqualTo(ORG_ID);
        assertThat(result.getSourceConnectorName()).isEqualTo("Tenant source");
        assertThat(result.getScope()).isEqualTo(IntegrationScope.USER);
    }

    @Test
    void orgAdminCannotCreateSystemOrMutateLegacySystemIntegration() {
        asOrgRole(OrganizationRole.ORGANIZATION_ADMIN);
        assertThrows(AccessDeniedException.class, () -> service.createIntegration(createRequest(IntegrationScope.SYSTEM)));
        IntegrationEntity legacy = IntegrationEntity.builder().scope(IntegrationScope.SYSTEM)
                .organizationId(ORG_ID).status(IntegrationStatus.DRAFT).build();
        when(integrationRepository.findByIdAndOrganizationId("system", ORG_ID)).thenReturn(Optional.of(legacy));
        assertThrows(AccessDeniedException.class, () -> service.updateIntegration("system", new UpdateIntegrationRequest()));
        assertThrows(AccessDeniedException.class, () -> service.publishIntegration("system"));
        assertThrows(AccessDeniedException.class, () -> service.deprecateIntegration("system"));
        assertThrows(AccessDeniedException.class, () -> service.deleteIntegration("system"));
        assertThrows(AccessDeniedException.class, () -> service.assignUseCase("system", new AssignUseCaseRequest()));
        assertThrows(AccessDeniedException.class, () -> service.removeUseCase("system", "wf"));
        verify(integrationRepository, never()).save(any());
        verifyNoInteractions(connectorRegistry, workflowDefinitionRepository, workflowAuditService);
    }

    @Test
    void rejectsForeignConnectorBeforeWritingIntegration() {
        asOrgRole(OrganizationRole.ORGANIZATION_ADMIN);
        when(connectorRegistry.findById("source", ORG_ID)).thenReturn(Optional.empty());
        assertThrows(ResourceNotFoundException.class, () -> service.createIntegration(createRequest(IntegrationScope.USER)));
        verifyNoInteractions(integrationRepository, workflowAuditService);
    }

    @Test
    void platformAdminCanCreateSystemIntegrationWithSystemConnectorsOnly() {
        when(connectorRegistry.findById("source", null)).thenReturn(Optional.of(new ConnectorManifest()));
        when(connectorRegistry.findById("destination", null)).thenReturn(Optional.of(new ConnectorManifest()));
        when(integrationRepository.save(any())).thenAnswer(inv -> {
            IntegrationEntity saved = inv.getArgument(0);
            saved.setId("int");
            return saved;
        });
        assertThat(service.createIntegration(createRequest(IntegrationScope.SYSTEM)).getScope())
                .isEqualTo(IntegrationScope.SYSTEM);
        verify(connectorRegistry, never()).findById("source", ORG_ID);
    }

    @Test
    void platformAdminCannotCreateSystemIntegrationUsingTenantOnlyConnector() {
        when(connectorRegistry.findById("source", null)).thenReturn(Optional.empty());
        assertThrows(ResourceNotFoundException.class, () -> service.createIntegration(createRequest(IntegrationScope.SYSTEM)));
        verifyNoInteractions(integrationRepository);
    }

    @Test
    void publishedSystemIntegrationCanBeReadButNotModifiedByOtherOrganization() {
        asOrgRole(OrganizationRole.ORGANIZATION_ADMIN);
        IntegrationEntity entity = IntegrationEntity.builder().scope(IntegrationScope.SYSTEM)
                .organizationId("org-b").ownerId("owner-b").status(IntegrationStatus.PUBLISHED)
                .name("Public integration").description("Public content").tags(List.of("public"))
                .systemCatalogApprovedAt(Instant.now()).systemCatalogApprovedBy("platform-admin")
                .sourceConnectorId("source").destinationConnectorId("destination").build();
        entity.setCreatedBy("creator-b");
        entity.setLastModifiedBy("editor-b");
        when(connectorRegistry.findById("source", null)).thenReturn(Optional.of(new ConnectorManifest()));
        when(connectorRegistry.findById("destination", null)).thenReturn(Optional.of(new ConnectorManifest()));
        entity.setId("sys");
        when(integrationRepository.findByIdAndOrganizationId("sys", ORG_ID)).thenReturn(Optional.empty());
        when(integrationRepository.findByIdAndScopeAndStatus("sys", IntegrationScope.SYSTEM, IntegrationStatus.PUBLISHED))
                .thenReturn(Optional.of(entity));
        IntegrationResponse publicResponse = service.getIntegration("sys");
        assertThat(publicResponse.getId()).isEqualTo("sys");
        assertThat(publicResponse.getName()).isEqualTo("Public integration");
        assertThat(publicResponse.getTags()).containsExactly("public");
        assertThat(publicResponse.getOrganizationId()).isNull();
        assertThat(publicResponse.getOwnerId()).isNull();
        assertThat(publicResponse.getCreatedBy()).isNull();
        assertThat(publicResponse.getLastModifiedBy()).isNull();
        assertThat(publicResponse.getCreatedAt()).isNull();
        assertThat(publicResponse.getUpdatedAt()).isNull();
        assertThrows(ResourceNotFoundException.class, () -> service.deprecateIntegration("sys"));
        verify(integrationRepository, never()).save(any());
    }

    @Test
    void legacyPublishedSystemIntegrationWithPrivateConnectorIsNotDisclosedToOtherOrg() {
        IntegrationEntity entity = IntegrationEntity.builder().scope(IntegrationScope.SYSTEM)
                .organizationId("org-b").status(IntegrationStatus.PUBLISHED)
                .sourceConnectorId("foreign-source").destinationConnectorId("destination")
                .systemCatalogApprovedAt(Instant.now()).systemCatalogApprovedBy("platform-admin").build();
        entity.setId("legacy");
        when(integrationRepository.findByIdAndOrganizationId("legacy", ORG_ID)).thenReturn(Optional.empty());
        when(integrationRepository.findByIdAndScopeAndStatus("legacy", IntegrationScope.SYSTEM, IntegrationStatus.PUBLISHED))
                .thenReturn(Optional.of(entity));
        when(integrationRepository.findByScopeAndStatus(IntegrationScope.SYSTEM, IntegrationStatus.PUBLISHED))
                .thenReturn(List.of(entity));
        when(connectorRegistry.findById("foreign-source", null)).thenReturn(Optional.empty());
        assertThrows(ResourceNotFoundException.class, () -> service.getIntegration("legacy"));
        assertThat(service.listIntegrations()).isEmpty();
    }

    @Test
    void legacyPublishedSystemWithPublicConnectorsStaysPrivateUntilPlatformApproval() {
        IntegrationEntity entity = IntegrationEntity.builder().scope(IntegrationScope.SYSTEM)
                .organizationId("org-b").status(IntegrationStatus.PUBLISHED)
                .sourceConnectorId("source").destinationConnectorId("destination")
                .name("Private tenant integration").description("Private metadata").build();
        entity.setId("legacy");
        when(integrationRepository.findByIdAndOrganizationId("legacy", ORG_ID)).thenReturn(Optional.empty());
        when(integrationRepository.findByIdAndScopeAndStatus("legacy", IntegrationScope.SYSTEM, IntegrationStatus.PUBLISHED))
                .thenReturn(Optional.of(entity));
        when(integrationRepository.findByScopeAndStatus(IntegrationScope.SYSTEM, IntegrationStatus.PUBLISHED))
                .thenReturn(List.of(entity));
        assertThrows(ResourceNotFoundException.class, () -> service.getIntegration("legacy"));
        assertThat(service.listIntegrations()).isEmpty();
        // Missing provenance must fail before even looking up potentially valid public connectors.
        verifyNoInteractions(connectorRegistry);
    }

    @Test
    void owningTenantCanReadLegacySystemAndPlatformAdminCanExplicitlyReapproveIt() {
        IntegrationEntity entity = IntegrationEntity.builder().scope(IntegrationScope.SYSTEM)
                .organizationId(ORG_ID).ownerId("owner-a").status(IntegrationStatus.PUBLISHED)
                .sourceConnectorId("source").destinationConnectorId("destination").build();
        entity.setId("legacy");
        when(integrationRepository.findByIdAndOrganizationId("legacy", ORG_ID)).thenReturn(Optional.of(entity));
        when(connectorRegistry.findById("source", null)).thenReturn(Optional.of(new ConnectorManifest()));
        when(connectorRegistry.findById("destination", null)).thenReturn(Optional.of(new ConnectorManifest()));
        assertThat(service.getIntegration("legacy").getOrganizationId()).isEqualTo(ORG_ID);
        assertThat(service.getIntegration("legacy").getOwnerId()).isEqualTo("owner-a");
        asOrgRole(OrganizationRole.ORGANIZATION_ADMIN);
        assertThrows(AccessDeniedException.class, () -> service.publishIntegration("legacy"));
        assertThat(entity.getSystemCatalogApprovedAt()).isNull();

        AuthContext.set(actorId, "session", true);
        service.publishIntegration("legacy");
        assertThat(entity.getSystemCatalogApprovedBy()).isEqualTo(actorId.toHexString());
        assertThat(entity.getSystemCatalogApprovedAt()).isNotNull();
        verify(integrationRepository).save(entity);
    }

    @Test
    void editingApprovedSystemCatalogContentRequiresNewExplicitPublication() {
        IntegrationEntity entity = IntegrationEntity.builder().scope(IntegrationScope.SYSTEM)
                .organizationId(ORG_ID).status(IntegrationStatus.PUBLISHED)
                .sourceConnectorId("source").destinationConnectorId("destination")
                .systemCatalogApprovedAt(Instant.now()).systemCatalogApprovedBy("admin").build();
        entity.setId("sys");
        when(integrationRepository.findByIdAndOrganizationId("sys", ORG_ID)).thenReturn(Optional.of(entity));
        when(integrationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        UpdateIntegrationRequest request = new UpdateIntegrationRequest();
        request.setName("Updated catalog entry");
        service.updateIntegration("sys", request);
        assertThat(entity.getSystemCatalogApprovedAt()).isNull();
        assertThat(entity.getSystemCatalogApprovedBy()).isNull();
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
                .sourceConnectorId("source").destinationConnectorId("destination")
                .systemCatalogApprovedAt(Instant.now()).systemCatalogApprovedBy("platform-admin")
                .build();
        when(connectorRegistry.findById("source", null)).thenReturn(Optional.of(new ConnectorManifest()));
        when(connectorRegistry.findById("destination", null)).thenReturn(Optional.of(new ConnectorManifest()));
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
