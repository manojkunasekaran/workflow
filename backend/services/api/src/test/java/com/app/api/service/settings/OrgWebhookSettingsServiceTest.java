package com.app.api.service.settings;

import com.app.api.context.AuthContext;
import com.app.api.dto.OrgWebhookSettingsUpdateRequest;
import com.app.api.service.organization.OrganizationAccess;
import com.app.common.entity.Organization;
import com.app.common.exception.ValidationException;
import com.app.persistence.repository.OrganizationRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrgWebhookSettingsServiceTest {

    @Mock
    private OrganizationRepository organizationRepository;

    @Mock
    private OrganizationAccess organizationAccess;

    private OrgWebhookSettingsService service;

    @BeforeEach
    void setUp() {
        service = new OrgWebhookSettingsService(organizationRepository, organizationAccess, new ObjectMapper());
    }

    @AfterEach
    void clearAuth() {
        AuthContext.clear();
    }

    @Test
    void getSettings_defaultsToOpenWebhooksDisallowed() {
        when(organizationAccess.requireOrganization()).thenReturn(organization("org-1", null));

        assertFalse(service.getSettings().isAllowOpenWebhooks());
    }

    @Test
    void updateSettings_storesFlagUnderWebhooksKey() {
        Organization org = organization("org-1", null);
        when(organizationAccess.requireOrganization()).thenReturn(org);
        AuthContext.set(new ObjectId(), "session-1", false);

        OrgWebhookSettingsUpdateRequest request = new OrgWebhookSettingsUpdateRequest();
        request.setAllowOpenWebhooks(true);
        service.updateSettings(request);

        verify(organizationRepository).save(org);
        assertTrue(org.getSettings().containsKey("webhooks"));
        assertTrue(service.getSettings().isAllowOpenWebhooks());
    }

    @Test
    void updateSettings_rejectsMissingFlag() {
        OrgWebhookSettingsUpdateRequest request = new OrgWebhookSettingsUpdateRequest();

        assertThrows(ValidationException.class, () -> service.updateSettings(request));
    }

    @Test
    void isOpenWebhooksAllowed_readsStoredFlag() {
        Map<String, Object> settings = new HashMap<>();
        settings.put("webhooks", Map.of("allowOpenWebhooks", true));
        when(organizationRepository.findById("org-1")).thenReturn(Optional.of(organization("org-1", settings)));

        assertTrue(service.isOpenWebhooksAllowed("org-1"));
    }

    @Test
    void isOpenWebhooksAllowed_falseForUnknownOrBlankOrganization() {
        when(organizationRepository.findById("missing")).thenReturn(Optional.empty());

        assertFalse(service.isOpenWebhooksAllowed("missing"));
        assertFalse(service.isOpenWebhooksAllowed(" "));
        assertFalse(service.isOpenWebhooksAllowed(null));
    }

    private static Organization organization(String id, Map<String, Object> settings) {
        Organization org = new Organization();
        org.setId(id);
        org.setSettings(settings);
        return org;
    }
}
