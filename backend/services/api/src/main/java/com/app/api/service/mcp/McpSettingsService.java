package com.app.api.service.mcp;

import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.service.WorkflowSourceWriteGuard;
import com.app.api.service.settings.OrganizationSettingsRevision;
import com.app.api.service.organization.OrganizationAccess;
import com.app.api.dto.McpRegenerateTokenResponse;
import com.app.api.dto.McpSettingsResponse;
import com.app.api.dto.McpSettingsUpdateRequest;
import com.app.common.entity.Organization;
import com.app.common.exception.ValidationException;
import com.app.common.model.settings.McpSettings;
import com.app.common.model.trigger.McpExposureMode;
import com.app.crypto.util.EncryptionService;
import com.app.persistence.repository.OrganizationRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.time.Instant;
import java.util.List;

@Service
@RequiredArgsConstructor
public class McpSettingsService {

    static final String SETTINGS_KEY = "mcp";
    private static final String TOKEN_PREFIX = "mcp_";

    private final OrganizationRepository organizationRepository;
    private final OrganizationAccess organizationAccess;
    private final WorkflowApiProperties apiProperties;
    private final ObjectMapper objectMapper;
    private final EncryptionService encryptionService;
    private final WorkflowSourceWriteGuard sourceWriteGuard;
    private final SecureRandom secureRandom = new SecureRandom();

    public McpSettingsResponse getSettings() {
        McpSettings settings = loadSettings();
        return toResponse(settings);
    }

    public McpSettingsResponse updateSettings(McpSettingsUpdateRequest request) {
        sourceWriteGuard.requireLegacyWrites();
        Organization organization = organizationAccess.requireOrganization();
        McpSettings current = loadSettings(organization);

        if (request.getEnabled() != null) {
            if (request.getEnabled()) {
                throw new ValidationException("MCP inbound server is temporarily unavailable");
            }
            current.setEnabled(request.getEnabled());
        }
        if (request.getExposureMode() != null) {
            current.setExposureMode(request.getExposureMode());
        }
        if (request.getGlobalEndpointPath() != null) {
            String path = request.getGlobalEndpointPath().trim();
            if (!path.startsWith("/")) {
                throw new ValidationException("globalEndpointPath must start with /");
            }
            current.setGlobalEndpointPath(path);
        }
        if (request.getAllowStdioTransport() != null) {
            current.setAllowStdioTransport(request.getAllowStdioTransport());
        }

        saveSettings(organization, current);
        return toResponse(current);
    }

    public McpRegenerateTokenResponse regenerateToken() {
        sourceWriteGuard.requireLegacyWrites();
        Organization organization = organizationAccess.requireOrganization();
        McpSettings current = loadSettings(organization);
        String plaintext = generateToken();
        current.setAuthTokenEncrypted(encryptionService.encrypt(plaintext));
        saveSettings(organization, current);
        return McpRegenerateTokenResponse.builder().token(plaintext).build();
    }

    public McpSettings getEffectiveSettings() {
        return loadSettings();
    }

    public boolean isServerEnabled() {
        return loadSettings().isEnabled();
    }

    public boolean isAnyServerEnabled() {
        if (getEffectiveSettings().isEnabled()) {
            return true;
        }
        List<Organization> organizations = organizationRepository.findAll();
        if (organizations == null) {
            return false;
        }
        for (Organization org : organizations) {
            Object raw = org != null && org.getSettings() != null ? org.getSettings().get(SETTINGS_KEY) : null;
            if (raw == null) {
                continue;
            }
            McpSettings parsed = objectMapper.convertValue(raw, McpSettings.class);
            if (parsed != null && parsed.isEnabled()) {
                return true;
            }
        }
        return false;
    }

    public boolean isStdioTransportAllowed() {
        return loadSettings().isAllowStdioTransport();
    }

    public boolean hasConfiguredToken() {
        return hasConfiguredToken(loadSettings());
    }

    public boolean validateBearerToken(String bearerToken) {
        if (bearerToken == null || bearerToken.isBlank()) {
            return false;
        }
        McpSettings settings = loadSettings();
        if (!hasConfiguredToken(settings)) {
            return false;
        }
        String expected = decryptToken(settings.getAuthTokenEncrypted());
        return constantTimeEquals(expected, bearerToken.trim());
    }

    private McpSettings loadSettings() {
        Organization org;
        try {
            org = organizationAccess.requireOrganization();
        } catch (ValidationException ex) {
            return defaultSettings();
        }

        return loadSettings(org);
    }

    private McpSettings loadSettings(Organization org) {
        Object raw = org.getSettings() != null ? org.getSettings().get(SETTINGS_KEY) : null;
        if (raw == null) {
            return defaultSettings();
        }
        return objectMapper.convertValue(raw, McpSettings.class);
    }

    private void saveSettings(Organization org, McpSettings settings) {
        Long revision = org.getSettingsRevision();
        long next = OrganizationSettingsRevision.next(revision);
        Instant now = Instant.now();
        OrganizationSettingsRevision.requireUpdated(org.getSettings() == null
                ? organizationRepository.initializeMcpSettings(org.getId(), revision, settings, next, now)
                : organizationRepository.compareAndSetMcpSettings(org.getId(), revision, settings, next, now));
    }

    private McpSettings defaultSettings() {
        return McpSettings.builder()
                .enabled(false)
                .exposureMode(McpExposureMode.BOTH)
                .globalEndpointPath("/mcp")
                .allowStdioTransport(false)
                .build();
    }

    private McpSettingsResponse toResponse(McpSettings settings) {
        String base = normalizeBaseUrl(apiProperties.getWebhook().getPublicBaseUrl());
        String globalPath = normalizePath(settings.getGlobalEndpointPath());

        return McpSettingsResponse.builder()
                .enabled(false)
                .configuredEnabled(settings.isEnabled())
                .inboundAvailable(false)
                .inboundUnavailableReason("MCP inbound server is temporarily unavailable")
                .exposureMode(settings.getExposureMode())
                .globalEndpointPath(globalPath)
                .globalEndpointUrl(base + globalPath)
                .authTokenMasked(maskToken(settings.getAuthTokenEncrypted()))
                .hasAuthToken(hasConfiguredToken(settings))
                .allowStdioTransport(settings.isAllowStdioTransport())
                .build();
    }

    private boolean hasConfiguredToken(McpSettings settings) {
        return settings.getAuthTokenEncrypted() != null && !settings.getAuthTokenEncrypted().isBlank();
    }

    private String maskToken(String encryptedToken) {
        if (encryptedToken == null || encryptedToken.isBlank()) {
            return null;
        }
        try {
            String plaintext = decryptToken(encryptedToken);
            if (plaintext.length() <= 4) {
                return TOKEN_PREFIX + "****";
            }
            return TOKEN_PREFIX + "****" + plaintext.substring(plaintext.length() - 4);
        } catch (RuntimeException e) {
            return TOKEN_PREFIX + "****";
        }
    }

    private String decryptToken(String encryptedToken) {
        return encryptionService.decrypt(encryptedToken);
    }

    private String generateToken() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private boolean constantTimeEquals(String expected, String actual) {
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }

    private String normalizeBaseUrl(String base) {
        if (base == null || base.isBlank()) {
            return "http://localhost:8080/rest";
        }
        return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    private String normalizePath(String path) {
        if (path == null || path.isBlank()) {
            return "/mcp";
        }
        return path.startsWith("/") ? path : "/" + path;
    }
}
