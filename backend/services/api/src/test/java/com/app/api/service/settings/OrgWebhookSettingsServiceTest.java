package com.app.api.service.settings;

import com.app.api.context.AuthContext;
import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.service.WorkflowSourceWriteGuard;
import com.app.common.model.settings.OrgWebhookSettings;
import java.time.Instant;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.never;
import com.app.api.dto.OrgWebhookSettingsUpdateRequest;
import com.app.api.service.organization.OrganizationAccess;
import com.app.common.entity.Organization;
import com.app.common.exception.ValidationException;
import com.app.persistence.repository.OrganizationRepository;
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
        service = new OrgWebhookSettingsService(organizationRepository, organizationAccess,
                new WorkflowSourceWriteGuard(new WorkflowApiProperties()));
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
        when(organizationRepository.initializeWebhookSettings(eq("org-1"), isNull(), any(OrgWebhookSettings.class),
                eq(1L), any(Instant.class))).thenReturn(1L);
        assertTrue(service.updateSettings(request).isAllowOpenWebhooks());
        verify(organizationRepository).initializeWebhookSettings(eq("org-1"), isNull(),
                argThat(OrgWebhookSettings::isAllowOpenWebhooks), eq(1L), any(Instant.class));
        verify(organizationRepository, never()).save(any());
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
    void malformedOrCoercedFlagsNeverEnableOpenWebhooks() {
        when(organizationRepository.findById("org-1")).thenReturn(
                Optional.of(organization("org-1", Map.of("webhooks", Map.of("allowOpenWebhooks", "true")))),
                Optional.of(organization("org-1", Map.of("webhooks", Map.of("allowOpenWebhooks", 1)))),
                Optional.of(organization("org-1", Map.of("webhooks", "true"))));
        assertFalse(service.isOpenWebhooksAllowed("org-1"));
        assertFalse(service.isOpenWebhooksAllowed("org-1"));
        assertFalse(service.isOpenWebhooksAllowed("org-1"));
    }

    @Test
    void stalePolicyCannotBeReturnedAsSuccessful() {
        Organization org = organization("org-1", Map.of("webhooks", Map.of("allowOpenWebhooks", false)));
        org.setSettingsRevision(5L);
        when(organizationAccess.requireOrganization()).thenReturn(org);
        OrgWebhookSettingsUpdateRequest request = new OrgWebhookSettingsUpdateRequest();
        request.setAllowOpenWebhooks(true);
        assertThrows(ValidationException.class, () -> service.updateSettings(request));
        verify(organizationRepository).compareAndSetWebhookSettings(eq("org-1"), eq(5L),
                argThat(OrgWebhookSettings::isAllowOpenWebhooks), eq(6L), any(Instant.class));
        verify(organizationRepository, never()).save(any());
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
