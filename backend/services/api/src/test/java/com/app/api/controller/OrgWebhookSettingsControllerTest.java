package com.app.api.controller;

import com.app.api.dto.OrgWebhookSettingsUpdateRequest;
import com.app.api.service.organization.OrganizationAdminAccess;
import com.app.api.service.settings.OrgWebhookSettingsService;
import com.app.common.exception.AccessDeniedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class OrgWebhookSettingsControllerTest {

    @Mock
    private OrgWebhookSettingsService service;

    @Mock
    private OrganizationAdminAccess orgAdminAccess;

    @Test
    void update_nonAdmin_isDeniedBeforeAnyChange() {
        doThrow(new AccessDeniedException("Organization administrator access required."))
                .when(orgAdminAccess).requireOrgAdmin();
        OrgWebhookSettingsController controller = new OrgWebhookSettingsController(service, orgAdminAccess);
        OrgWebhookSettingsUpdateRequest request = new OrgWebhookSettingsUpdateRequest();
        request.setAllowOpenWebhooks(true);

        assertThrows(AccessDeniedException.class, () -> controller.updateSettings(request));
        verifyNoInteractions(service);
    }

    @Test
    void update_admin_delegatesToService() {
        OrgWebhookSettingsController controller = new OrgWebhookSettingsController(service, orgAdminAccess);
        OrgWebhookSettingsUpdateRequest request = new OrgWebhookSettingsUpdateRequest();
        request.setAllowOpenWebhooks(false);

        controller.updateSettings(request);

        verify(orgAdminAccess).requireOrgAdmin();
        verify(service).updateSettings(request);
    }

    @Test
    void read_isNotRestrictedToAdmins() {
        OrgWebhookSettingsController controller = new OrgWebhookSettingsController(service, orgAdminAccess);

        controller.getSettings();

        verify(service).getSettings();
        verifyNoInteractions(orgAdminAccess);
    }
}
