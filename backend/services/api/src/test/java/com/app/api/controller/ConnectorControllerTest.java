package com.app.api.controller;

import com.app.api.dto.ConnectorTestRequest;
import com.app.api.dto.ConnectorTestResult;
import com.app.api.service.ConnectorTestService;
import com.app.api.service.organization.OrganizationAccess;
import com.app.api.service.organization.OrganizationAdminAccess;
import com.app.common.exception.AccessDeniedException;
import com.app.persistence.repository.OrganizationRepository;
import com.app.common.connector.ConnectorManifest;
import com.app.common.connector.ConnectorScope;
import com.app.common.exception.ResourceNotFoundException;
import com.app.persistence.connector.ConnectorRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Collections;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(ConnectorController.class)
@AutoConfigureMockMvc(addFilters = false)
public class ConnectorControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private ConnectorRegistry connectorRegistry;

    @MockBean
    private ConnectorTestService connectorTestService;

    @MockBean
    private OrganizationAccess organizationAccess;

    @MockBean
    private OrganizationAdminAccess orgAdminAccess;

    @MockBean
    private OrganizationRepository organizationRepository;

    private ConnectorManifest tenantManifest;
    private ConnectorManifest systemManifest;

    private static final String DEFAULT_ORG_ID = "platform-admin-org";

    @BeforeEach
    void setUp() {
        when(organizationAccess.requireOrganizationId()).thenReturn(DEFAULT_ORG_ID);
        when(organizationRepository.existsById(DEFAULT_ORG_ID)).thenReturn(true);
        tenantManifest = new ConnectorManifest();
        tenantManifest.setId("id-1");
        tenantManifest.setConnectorId("slack");
        tenantManifest.setScope(ConnectorScope.ORGANIZATION);
        tenantManifest.setOrganizationId(DEFAULT_ORG_ID);

        systemManifest = new ConnectorManifest();
        systemManifest.setId("id-2");
        systemManifest.setConnectorId("jira");
        systemManifest.setScope(ConnectorScope.SYSTEM);
        systemManifest.setOrganizationId(null);
    }

    @Test
    void memberCannotWriteConnectorsButCanRead() throws Exception {
        doThrow(new AccessDeniedException("Organization administrator access required."))
                .when(orgAdminAccess).requireOrgAdmin();
        mockMvc.perform(post("/connectors").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/connectors/slack").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(delete("/connectors/slack")).andExpect(status().isForbidden());
        verifyNoInteractions(connectorRegistry);

        when(connectorRegistry.listAll(DEFAULT_ORG_ID)).thenReturn(Collections.singletonList(systemManifest));
        mockMvc.perform(get("/connectors")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].connectorId").value("jira"));
    }

    @Test
    void testListAll() throws Exception {
        when(connectorRegistry.listAll(DEFAULT_ORG_ID)).thenReturn(Collections.singletonList(tenantManifest));

        mockMvc.perform(get("/connectors"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].connectorId").value("slack"));
    }

    @Test
    void testGetConnector_Success() throws Exception {
        when(connectorRegistry.findById("slack", DEFAULT_ORG_ID)).thenReturn(Optional.of(tenantManifest));

        mockMvc.perform(get("/connectors/slack"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.connectorId").value("slack"));
    }

    @Test
    void testGetConnector_NotFound() throws Exception {
        when(connectorRegistry.findById("unknown", DEFAULT_ORG_ID)).thenReturn(Optional.empty());

        mockMvc.perform(get("/connectors/unknown"))
                .andExpect(status().isNotFound());
    }

    @Test
    void testCreateConnector() throws Exception {
        ConnectorManifest newManifest = new ConnectorManifest();
        newManifest.setConnectorId("new-conn");

        when(connectorRegistry.createOrganizationConnector(any(ConnectorManifest.class), eq(DEFAULT_ORG_ID)))
                .thenAnswer(i -> {
                    ConnectorManifest m = i.getArgument(0);
                    m.setId("new-id");
                    m.setScope(ConnectorScope.ORGANIZATION);
                    m.setOrganizationId(DEFAULT_ORG_ID);
                    return m;
                });

        mockMvc.perform(post("/connectors")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(newManifest)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("new-id"))
                .andExpect(jsonPath("$.scope").value("ORGANIZATION"))
                .andExpect(jsonPath("$.organizationId").value(DEFAULT_ORG_ID));
    }

    @Test
    void testCreateConnector_neverUsesClientSuppliedRowOrScope() throws Exception {
        ConnectorManifest body = new ConnectorManifest();
        body.setId("sys-id");
        body.setConnectorId("jira");
        body.setScope(ConnectorScope.SYSTEM);
        body.setOrganizationId("other-org");

        when(connectorRegistry.createOrganizationConnector(any(ConnectorManifest.class), eq(DEFAULT_ORG_ID)))
                .thenReturn(tenantManifest);

        mockMvc.perform(post("/connectors")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isOk());

        // The organization always comes from the caller's context, never from the body.
        verify(connectorRegistry).createOrganizationConnector(any(ConnectorManifest.class), eq(DEFAULT_ORG_ID));
        verify(connectorRegistry, never()).save(any(ConnectorManifest.class));
    }

    @Test
    void testUpdateConnector_Success() throws Exception {
        when(connectorRegistry.updateOrganizationConnector(eq("slack"), any(ConnectorManifest.class), eq(DEFAULT_ORG_ID)))
                .thenReturn(tenantManifest);

        ConnectorManifest updatedManifest = new ConnectorManifest();
        updatedManifest.setConnectorId("slack");

        mockMvc.perform(put("/connectors/slack")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(updatedManifest)))
                .andExpect(status().isOk());

        verify(connectorRegistry).updateOrganizationConnector(eq("slack"), any(ConnectorManifest.class), eq(DEFAULT_ORG_ID));
    }

    @Test
    void testUpdateConnector_SystemConnector_IsNotFound() throws Exception {
        // A SYSTEM row is never an organization row, so the registry reports it as not found.
        when(connectorRegistry.updateOrganizationConnector(eq("jira"), any(ConnectorManifest.class), eq(DEFAULT_ORG_ID)))
                .thenThrow(new ResourceNotFoundException("ConnectorManifest", "jira"));

        ConnectorManifest updatedManifest = new ConnectorManifest();
        updatedManifest.setConnectorId("jira");

        mockMvc.perform(put("/connectors/jira")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(updatedManifest)))
                .andExpect(status().isNotFound());
    }

    @Test
    void testUpdateConnector_OtherOrganization_IsNotFound() throws Exception {
        when(connectorRegistry.updateOrganizationConnector(eq("slack"), any(ConnectorManifest.class), eq(DEFAULT_ORG_ID)))
                .thenThrow(new ResourceNotFoundException("ConnectorManifest", "slack"));

        mockMvc.perform(put("/connectors/slack")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new ConnectorManifest())))
                .andExpect(status().isNotFound());
    }

    @Test
    void testDeleteConnector_Success() throws Exception {
        when(connectorRegistry.findOrganizationConnector("slack", DEFAULT_ORG_ID)).thenReturn(Optional.of(tenantManifest));

        mockMvc.perform(delete("/connectors/slack"))
                .andExpect(status().isOk());

        verify(connectorRegistry).delete("id-1");
    }

    @Test
    void testDeleteConnector_SystemOrOtherOrg_IsNotFound() throws Exception {
        when(connectorRegistry.findOrganizationConnector("jira", DEFAULT_ORG_ID)).thenReturn(Optional.empty());

        mockMvc.perform(delete("/connectors/jira"))
                .andExpect(status().isNotFound());

        verify(connectorRegistry, never()).delete(anyString());
    }

    @Test
    void testTestAction() throws Exception {
        ConnectorTestRequest request = new ConnectorTestRequest();
        ConnectorTestResult result = ConnectorTestResult.builder().success(true).build();

        when(connectorTestService.testAction(eq("slack"), any(ConnectorTestRequest.class))).thenReturn(result);

        mockMvc.perform(post("/connectors/slack/test")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }
}
