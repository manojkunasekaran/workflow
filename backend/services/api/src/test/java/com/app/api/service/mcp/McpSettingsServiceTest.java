package com.app.api.service.mcp;

import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.service.WorkflowSourceWriteGuard;
import com.app.common.model.settings.McpSettings;
import java.time.Instant;
import static org.mockito.ArgumentMatchers.*;
import com.app.api.dto.McpSettingsUpdateRequest;
import com.app.api.service.organization.OrganizationAccess;
import com.app.common.entity.Organization;
import com.app.common.exception.ValidationException;
import com.app.common.model.trigger.McpExposureMode;
import com.app.crypto.util.EncryptionService;
import com.app.persistence.repository.OrganizationRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class McpSettingsServiceTest {

    @Mock
    private OrganizationRepository organizationRepository;

    @Mock
    private OrganizationAccess organizationAccess;

    @Mock
    private EncryptionService encryptionService;

    private McpSettingsService service;
    private Organization org;

    @BeforeEach
    void setUp() {
        WorkflowApiProperties properties = new WorkflowApiProperties();
        service = new McpSettingsService(
                organizationRepository, organizationAccess, properties, new ObjectMapper(), encryptionService,
                new WorkflowSourceWriteGuard(properties));
        org = new Organization();
        org.setId("org-1");
        org.setSettings(new HashMap<>());
        when(organizationAccess.requireOrganization()).thenReturn(org);
    }

    @Test
    void getSettings_returnsDefaultsWhenMissing() {
        var response = service.getSettings();
        assertFalse(response.isEnabled());
        assertEquals(McpExposureMode.BOTH, response.getExposureMode());
        assertEquals("/mcp", response.getGlobalEndpointPath());
    }

    @Test
    void getSettings_reportsContainmentWithoutDiscardingExistingPreference() {
        org.setSettings(Map.of(McpSettingsService.SETTINGS_KEY,
                Map.of("enabled", true, "globalEndpointPath", "/legacy-mcp",
                        "allowStdioTransport", true, "authTokenEncrypted", "enc_token")));
        when(encryptionService.decrypt("enc_token")).thenReturn("mcp_testtoken1234");

        var response = service.getSettings();

        assertFalse(response.isEnabled());
        assertTrue(response.isConfiguredEnabled());
        assertFalse(response.isInboundAvailable());
        assertNotNull(response.getInboundUnavailableReason());
        assertTrue(response.isAllowStdioTransport());
        assertEquals("/legacy-mcp", response.getGlobalEndpointPath());
        assertTrue(service.isStdioTransportAllowed());
        assertTrue(service.getEffectiveSettings().isEnabled());
        verify(organizationRepository, never()).save(any());
    }

    @Test
    void updateSettings_rejectsEnableEvenWithConfiguredToken() {
        org.setSettings(Map.of(McpSettingsService.SETTINGS_KEY,
                Map.of("enabled", false, "authTokenEncrypted", "enc_token")));
        McpSettingsUpdateRequest request = new McpSettingsUpdateRequest();
        request.setEnabled(true);

        var failure = assertThrows(ValidationException.class, () -> service.updateSettings(request));
        assertEquals("MCP inbound server is temporarily unavailable", failure.getMessage());
        verify(organizationRepository, never()).save(any());
    }

    @Test
    void updateSettings_rejectsEnableWithoutToken() {
        McpSettingsUpdateRequest request = new McpSettingsUpdateRequest();
        request.setEnabled(true);
        assertThrows(ValidationException.class, () -> service.updateSettings(request));
    }

    @Test
    void regenerateToken_returnsPlaintextAndPersistsEncrypted() {
        when(organizationRepository.compareAndSetMcpSettings(eq("org-1"), isNull(), any(McpSettings.class),
                eq(1L), any(Instant.class))).thenReturn(1L);
        when(encryptionService.encrypt(any())).thenAnswer(inv -> "enc_" + inv.getArgument(0));

        var response = service.regenerateToken();

        assertNotNull(response.getToken());
        assertTrue(response.getToken().startsWith("mcp_"));
        verify(encryptionService).encrypt(response.getToken());
        verify(organizationRepository).compareAndSetMcpSettings(eq("org-1"), isNull(),
                argThat(settings -> ("enc_" + response.getToken()).equals(settings.getAuthTokenEncrypted())),
                eq(1L), any(Instant.class));
        verify(organizationRepository, never()).save(any());
    }

    @Test
    void staleTokenRegenerationDoesNotReturnPlaintextOrOverwriteNewerSettings() {
        org.setSettingsRevision(5L);
        when(encryptionService.encrypt(any())).thenAnswer(inv -> "enc_" + inv.getArgument(0));
        assertThrows(ValidationException.class, () -> service.regenerateToken());
        verify(organizationRepository).compareAndSetMcpSettings(eq("org-1"), eq(5L),
                any(McpSettings.class), eq(6L), any(Instant.class));
        verify(organizationRepository, never()).save(any());
    }

    @Test
    void isAnyServerEnabled_returnsTrueWhenAnotherOrgHasMcpEnabledOrContextIsUnset() {
        when(organizationAccess.requireOrganization()).thenThrow(new ValidationException("No org context"));
        Organization orgDisabled = new Organization();
        orgDisabled.setId("org-1");
        orgDisabled.setSettings(Map.of(McpSettingsService.SETTINGS_KEY, Map.of("enabled", false)));

        Organization orgEnabled = new Organization();
        orgEnabled.setId("org-2");
        orgEnabled.setSettings(Map.of(McpSettingsService.SETTINGS_KEY, Map.of("enabled", true)));

        when(organizationRepository.findAll()).thenReturn(List.of(orgDisabled));
        assertFalse(service.isAnyServerEnabled());

        when(organizationRepository.findAll()).thenReturn(List.of(orgDisabled, orgEnabled));
        assertTrue(service.isAnyServerEnabled());
    }
}
