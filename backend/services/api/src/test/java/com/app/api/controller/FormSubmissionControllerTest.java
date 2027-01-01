package com.app.api.controller;

import com.app.api.config.GlobalExceptionHandler;
import com.app.api.service.form.FormSubmissionQueryService;
import com.app.api.service.organization.OrganizationAccess;
import com.app.persistence.repository.FormSubmissionRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(FormSubmissionController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import(GlobalExceptionHandler.class)
class FormSubmissionControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private OrganizationAccess organizationAccess;

    @MockBean
    private FormSubmissionRepository submissionRepository;

    @MockBean
    private FormSubmissionQueryService submissionQueryService;

    @Test
    void listSubmissions_clampsPageSizeAllowsValidSortAndRejectsUnsupportedSort() throws Exception {
        when(organizationAccess.requireOrganizationId()).thenReturn("org-1");
        when(submissionRepository.findByOrganizationIdAndWorkflowDefinitionId(eq("org-1"), eq("wf-1"), any()))
                .thenReturn(Page.empty());
        when(submissionQueryService.mapPage(any())).thenReturn(Page.empty());

        mockMvc.perform(get("/workflows/wf-1/form-submissions")
                        .param("size", "500")
                        .param("sort", "createdAt,desc"))
                .andExpect(status().isOk());

        ArgumentCaptor<Pageable> captor = ArgumentCaptor.forClass(Pageable.class);
        verify(submissionRepository).findByOrganizationIdAndWorkflowDefinitionId(
                eq("org-1"), eq("wf-1"), captor.capture());
        assertThat(captor.getValue().getPageSize()).isEqualTo(100);

        mockMvc.perform(get("/workflows/wf-1/form-submissions")
                        .param("sort", "$where,asc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.message").value("Unsupported sort property"));
    }
}
