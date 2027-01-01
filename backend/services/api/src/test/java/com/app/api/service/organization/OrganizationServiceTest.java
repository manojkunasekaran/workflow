package com.app.api.service.organization;

import com.app.api.dto.CreateOrganizationRequest;
import com.app.api.dto.UpdateOrganizationRequest;
import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.service.WorkflowSourceWriteGuard;
import com.app.common.entity.Organization;
import com.app.common.exception.ValidationException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.assertThrows;
import com.app.persistence.repository.OrganizationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.ArgumentMatchers.eq;

class OrganizationServiceTest {

    private OrganizationRepository organizationRepository;
    private com.app.persistence.repository.OrganizationMembershipRepository membershipRepository;
    private com.app.persistence.repository.WorkflowDefinitionRepository workflowDefinitionRepository;
    private OrganizationService service;

    @BeforeEach
    void setUp() {
        organizationRepository = mock(OrganizationRepository.class);
        membershipRepository = mock(com.app.persistence.repository.OrganizationMembershipRepository.class);
        workflowDefinitionRepository = mock(com.app.persistence.repository.WorkflowDefinitionRepository.class);
        service = new OrganizationService(organizationRepository, membershipRepository, workflowDefinitionRepository,
                new WorkflowSourceWriteGuard(new WorkflowApiProperties()));
    }

    @Test
    void platformMetadataNeverSerializesRawArbitrarySettings() throws Exception {
        Organization org = new Organization();
        org.setId("org-1");
        org.setName("Example");
        org.setSettings(Map.of("mcp", Map.of("authTokenEncrypted", "synthetic-ciphertext"),
                "unknown", Map.of("nested", List.of(Map.of("secret", "synthetic-credential")))));
        when(organizationRepository.findAll()).thenReturn(List.of(org));
        when(organizationRepository.findById("org-1")).thenReturn(Optional.of(org));
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        String listing = mapper.writeValueAsString(service.listOrganizations());
        String detail = mapper.writeValueAsString(service.getOrganization("org-1"));
        for (String json : List.of(listing, detail)) {
            assertThat(json).contains("Example").doesNotContain("settings", "synthetic-ciphertext",
                    "synthetic-credential", "authTokenEncrypted", "unknown");
        }
    }

    @Test
    void arbitrarySettingsReplacementDeniedBeforeRepositoryOrOtherEffects() {
        UpdateOrganizationRequest request = new UpdateOrganizationRequest();
        request.setName("Rename attempt");
        request.setSettings(Map.of("mcp", Map.of("enabled", true, "authTokenEncrypted", "untrusted")));
        assertThrows(ValidationException.class, () -> service.updateOrganization("org-1", request));
        verifyNoInteractions(organizationRepository, membershipRepository, workflowDefinitionRepository);
    }

    @Test
    void renameUsesTargetedUpdateRatherThanSavingStaleSettings() {
        Organization current = new Organization();
        current.setId("org-1");
        current.setName("Renamed");
        current.setSettings(Map.of("webhooks", Map.of("allowOpenWebhooks", false)));
        when(organizationRepository.findById("org-1")).thenReturn(Optional.of(current));
        UpdateOrganizationRequest request = new UpdateOrganizationRequest();
        request.setName("Renamed");
        assertThat(service.updateOrganization("org-1", request).getName()).isEqualTo("Renamed");
        verify(organizationRepository).updateDisplayName(eq("org-1"), eq("Renamed"), any(Instant.class));
        verify(organizationRepository, never()).save(any());
        assertThat(current.getSettings()).containsKey("webhooks");
    }

    @Test
    void createAssignsIdAndName() {
        when(organizationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        CreateOrganizationRequest req = new CreateOrganizationRequest();
        req.setName("Acme");
        var response = service.createOrganization(req);
        assertThat(response.getName()).isEqualTo("Acme");
        assertThat(response.getId()).isNotBlank();
    }
}
