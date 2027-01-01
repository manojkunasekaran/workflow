package com.app.api.controller.admin;

import com.app.api.service.IntegrationCredentialService;
import com.app.api.service.auth.PlatformAdminAccess;
import com.app.common.entity.IntegrationCredential;
import com.app.common.exception.AccessDeniedException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(AdminConnectionController.class)
class AdminConnectionControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private IntegrationCredentialService credentialService;

    @MockBean
    private PlatformAdminAccess platformAdminAccess;

    @Test
    void createSystemConnection_memberIsForbiddenAndNothingIsSaved() throws Exception {
        doThrow(new AccessDeniedException("Platform administrator access required."))
                .when(platformAdminAccess).requirePlatformAdmin();

        mockMvc.perform(post("/api/v1/admin/connections")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden());

        verify(credentialService, never()).createCredential(any(IntegrationCredential.class));
    }

    @Test
    void createSystemConnection_platformAdminCreatesPlatformScopedCredential() throws Exception {
        when(credentialService.createCredential(any(IntegrationCredential.class)))
                .thenReturn(new IntegrationCredential());

        mockMvc.perform(post("/api/v1/admin/connections")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk());

        verify(credentialService).createCredential(any(IntegrationCredential.class));
    }
}
