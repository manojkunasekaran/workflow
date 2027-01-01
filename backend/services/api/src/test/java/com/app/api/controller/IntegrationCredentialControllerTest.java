package com.app.api.controller;

import com.app.api.dto.CredentialWriteRequest;
import com.app.api.exception.CredentialMutationRejected;
import com.app.api.service.IntegrationCredentialService;
import com.app.common.exception.AccessDeniedException;
import com.app.common.exception.ValidationException;
import com.app.common.entity.IntegrationCredential;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

// Should read the rules before creating/updating the test files
@WebMvcTest(IntegrationCredentialController.class)
@AutoConfigureMockMvc(addFilters = false) // Bypass security for unit test
public class IntegrationCredentialControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private IntegrationCredentialService service;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void getAllCredentials_shouldReturnList() throws Exception {
        IntegrationCredential cred = new IntegrationCredential();
        cred.setId("cred-123");
        cred.setName("Test");

        when(service.getAllCredentials()).thenReturn(List.of(cred));

        mockMvc.perform(get("/credentials"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value("cred-123"))
                .andExpect(jsonPath("$[0].name").value("Test"));
    }

    @Test
    void getCredential_shouldReturnCredential() throws Exception {
        IntegrationCredential cred = new IntegrationCredential();
        cred.setId("cred-123");

        when(service.getCredentialById("cred-123")).thenReturn(Optional.of(cred));

        mockMvc.perform(get("/credentials/cred-123"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("cred-123"));
    }

    @Test
    void createCredential_shouldReturnCreated() throws Exception {
        IntegrationCredential req = new IntegrationCredential();
        req.setName("New Cred");

        IntegrationCredential res = new IntegrationCredential();
        res.setId("cred-123");
        res.setName("New Cred");

        when(service.createCredential(any(CredentialWriteRequest.class))).thenReturn(res);

        mockMvc.perform(post("/credentials")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("cred-123"));
    }

    @Test
    void updateCredential_shouldReturnUpdated() throws Exception {
        IntegrationCredential req = new IntegrationCredential();
        req.setName("Updated Cred");

        IntegrationCredential res = new IntegrationCredential();
        res.setId("cred-123");
        res.setName("Updated Cred");

        when(service.updateCredential(eq("cred-123"), any(CredentialWriteRequest.class))).thenReturn(res);

        mockMvc.perform(put("/credentials/cred-123")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Updated Cred"));
    }

    @Test
    void deleteCredential_shouldReturnNoContent() throws Exception {
        mockMvc.perform(delete("/credentials/cred-123"))
                .andExpect(status().isNoContent());
        verify(service).deleteCredential("cred-123");
        verify(service, never()).getCredentialById("cred-123");
    }

    @Test
    void collectionPostNeverDispatchesAnIdBearingWriteToUpdate() throws Exception {
        when(service.createCredential(any(CredentialWriteRequest.class)))
                .thenThrow(new ValidationException("A credential ID cannot be supplied in the request body."));
        mockMvc.perform(post("/credentials").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"foreign-credential\",\"name\":\"Bogus\"}"))
                .andExpect(status().isBadRequest());
        verify(service, never()).updateCredential(any(String.class), any(CredentialWriteRequest.class));
    }

    @Test
    void managementDenialAndCasConflictAreFixedSafeResponses() throws Exception {
        doThrow(new AccessDeniedException("Organization administrator access required."))
                .when(service).deleteCredential("shared");
        mockMvc.perform(delete("/credentials/shared")).andExpect(status().isForbidden());

        when(service.updateCredential(eq("shared"), any(CredentialWriteRequest.class)))
                .thenThrow(new CredentialMutationRejected(CredentialMutationRejected.Reason.CONFLICT));
        mockMvc.perform(put("/credentials/shared").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isConflict())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.errorCode").value("CREDENTIAL_WRITE_CONFLICT"));
    }

    @Test
    void verifyMcp_shouldReturnCredential() throws Exception {
        IntegrationCredential cred = new IntegrationCredential();
        cred.setId("cred-123");
        cred.setType("MCP_SERVER");
        when(service.verifyMcpConnection("cred-123")).thenReturn(cred);

        mockMvc.perform(post("/credentials/cred-123/mcp/verify"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("cred-123"));
    }

    @Test
    void listMcpTools_shouldReturnTools() throws Exception {
        when(service.listMcpTools("cred-123")).thenReturn(List.of());

        mockMvc.perform(get("/credentials/cred-123/mcp/tools"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray());
    }
}


