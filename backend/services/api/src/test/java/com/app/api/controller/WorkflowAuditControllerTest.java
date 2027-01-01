package com.app.api.controller;

import com.app.api.config.GlobalExceptionHandler;
import com.app.api.config.AuthProperties;
import com.app.api.dto.WorkflowAuditLogResponse;
import com.app.api.service.WorkflowAuditService;
import com.app.common.enums.WorkflowAuditAction;
import com.app.common.exception.ValidationException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageImpl;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(value = WorkflowAuditController.class, properties = "workflow.auth.mode=demo")
@AutoConfigureMockMvc(addFilters = false)
@Import({GlobalExceptionHandler.class, AuthProperties.class})
class WorkflowAuditControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private WorkflowAuditService auditService;

    @Test
    void listOrganizationAudits_passesFiltersAndReturnsPage() throws Exception {
        WorkflowAuditLogResponse entry = WorkflowAuditLogResponse.builder()
                .id("aud-1")
                .organizationId("org-1")
                .workflowDefinitionId("wf-1")
                .action(WorkflowAuditAction.PUBLISHED)
                .actorEmail("admin@workflow.local")
                .timestamp(Instant.parse("2026-12-25T10:00:00Z"))
                .build();

        when(auditService.getOrganizationAudits(any(), any(), any(), any(), any(), any()))
                .thenReturn(new PageImpl<>(List.of(entry)));

        mockMvc.perform(get("/audits")
                        .param("workflowDefinitionId", "wf-1")
                        .param("action", "PUBLISHED")
                        .param("actor", "admin")
                        .param("from", "2026-12-24T00:00:00Z")
                        .param("to", "2026-12-26T00:00:00Z"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].id").value("aud-1"))
                .andExpect(jsonPath("$.content[0].action").value("PUBLISHED"));

        verify(auditService).getOrganizationAudits(
                eq("wf-1"),
                eq(WorkflowAuditAction.PUBLISHED),
                eq("admin"),
                eq(Instant.parse("2026-12-24T00:00:00Z")),
                eq(Instant.parse("2026-12-26T00:00:00Z")),
                any());
    }

    @Test
    void listOrganizationAudits_invalidEnumOrInstantReturns400() throws Exception {
        mockMvc.perform(get("/audits").param("action", "NOT_AN_ACTION"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("BAD_REQUEST"));

        mockMvc.perform(get("/audits").param("from", "not-a-timestamp"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("BAD_REQUEST"));
    }

    @Test
    void mutationMethodsOnAudits_areRejected() throws Exception {
        mockMvc.perform(put("/audits")).andExpect(status().isMethodNotAllowed());
        mockMvc.perform(delete("/audits")).andExpect(status().isMethodNotAllowed());
    }

    @Test
    void listOrganizationAudits_unsupportedSortReturns400() throws Exception {
        when(auditService.getOrganizationAudits(any(), any(), any(), any(), any(), any()))
                .thenThrow(new ValidationException("Unsupported sort property"));

        mockMvc.perform(get("/audits").param("sort", "$where,asc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.message").value("Unsupported sort property"));
    }
}
