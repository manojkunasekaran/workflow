package com.app.api.controller;

import com.app.api.config.GlobalExceptionHandler;
import com.app.api.dto.McpAuditLogResponse;
import com.app.api.dto.McpRegenerateTokenResponse;
import com.app.api.dto.McpSettingsResponse;
import com.app.api.service.mcp.McpAuditService;
import com.app.api.service.mcp.McpSettingsService;
import com.app.api.service.mcp.McpStreamableServerService;
import com.app.api.service.organization.OrganizationAdminAccess;
import com.app.common.exception.AccessDeniedException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageImpl;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;

import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(McpSettingsController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import(GlobalExceptionHandler.class)
class McpSettingsControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private McpSettingsService mcpSettingsService;

    @MockBean
    private McpAuditService mcpAuditService;

    @MockBean
    private McpStreamableServerService mcpStreamableServerService;

    @MockBean
    private OrganizationAdminAccess orgAdminAccess;

    @Test
    void getLogs_returnsOrgScopedDtosWithoutOrganizationIdLeak() throws Exception {
        McpAuditLogResponse dto = McpAuditLogResponse.builder()
                .id("log-1")
                .registrationId("reg-1")
                .workflowDefinitionId("wf-1")
                .endpoint("/mcp")
                .toolName("my_tool")
                .authSuccess(true)
                .success(true)
                .executionId("exec-1")
                .timestamp(Instant.parse("2026-12-25T10:00:00Z"))
                .durationMs(10L)
                .build();
        when(mcpAuditService.getLogs(any())).thenReturn(new PageImpl<>(List.of(dto)));

        mockMvc.perform(get("/settings/mcp/logs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].id").value("log-1"))
                .andExpect(jsonPath("$.content[0].toolName").value("my_tool"))
                .andExpect(content().string(not(containsString("organizationId"))));
    }

    @Test
    void updateSettingsAndRegenerateToken_requireOrgAdmin() throws Exception {
        doThrow(new AccessDeniedException("Admin required")).when(orgAdminAccess).requireOrgAdmin();

        mockMvc.perform(put("/settings/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/settings/mcp/regenerate-token"))
                .andExpect(status().isForbidden());
    }

    @Test
    void updateSettings_asOrgAdmin_refreshesTools() throws Exception {
        when(mcpSettingsService.updateSettings(any())).thenReturn(McpSettingsResponse.builder().enabled(true).build());

        mockMvc.perform(put("/settings/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true));

        verify(mcpStreamableServerService).refreshTools();

        when(mcpSettingsService.regenerateToken()).thenReturn(McpRegenerateTokenResponse.builder().token("mcp_tok").build());
        mockMvc.perform(post("/settings/mcp/regenerate-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").value("mcp_tok"));
    }
}
