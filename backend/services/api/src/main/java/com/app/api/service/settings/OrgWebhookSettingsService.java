package com.app.api.service.settings;

import com.app.api.context.AuthContext;
import com.app.api.dto.OrgWebhookSettingsResponse;
import com.app.api.dto.OrgWebhookSettingsUpdateRequest;
import com.app.api.service.organization.OrganizationAccess;
import com.app.common.entity.Organization;
import com.app.common.exception.ValidationException;
import com.app.common.model.settings.OrgWebhookSettings;
import com.app.persistence.repository.OrganizationRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Map;

/**
 * Organization webhook policy, stored under {@code Organization.settings.webhooks}
 * (the same pattern as appearance and MCP settings).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrgWebhookSettingsService {

    static final String SETTINGS_KEY = "webhooks";

    private final OrganizationRepository organizationRepository;
    private final OrganizationAccess organizationAccess;
    private final ObjectMapper objectMapper;

    public OrgWebhookSettingsResponse getSettings() {
        return toResponse(load(organizationAccess.requireOrganization()));
    }

    /** Authorization (organization administrator) is enforced by the calling controller. */
    public OrgWebhookSettingsResponse updateSettings(OrgWebhookSettingsUpdateRequest request) {
        if (request.getAllowOpenWebhooks() == null) {
            throw new ValidationException("allowOpenWebhooks is required");
        }
        Organization org = organizationAccess.requireOrganization();
        OrgWebhookSettings settings = load(org);
        settings.setAllowOpenWebhooks(request.getAllowOpenWebhooks());

        Map<String, Object> settingsMap = org.getSettings() != null
                ? new HashMap<>(org.getSettings())
                : new HashMap<>();
        settingsMap.put(SETTINGS_KEY, settings);
        org.setSettings(settingsMap);
        organizationRepository.save(org);

        log.info("Open webhooks set to {} for organization {} by user {}",
                settings.isAllowOpenWebhooks(), org.getId(), AuthContext.requireUserId().toHexString());
        return toResponse(settings);
    }

    /**
     * Used on the public inbound path, where no organization context exists.
     * Unknown organizations are treated as not allowing open webhooks.
     */
    public boolean isOpenWebhooksAllowed(String organizationId) {
        if (organizationId == null || organizationId.isBlank()) {
            return false;
        }
        return organizationRepository.findById(organizationId)
                .map(this::load)
                .map(OrgWebhookSettings::isAllowOpenWebhooks)
                .orElse(false);
    }

    private OrgWebhookSettings load(Organization org) {
        Object raw = org.getSettings() != null ? org.getSettings().get(SETTINGS_KEY) : null;
        if (raw == null) {
            return OrgWebhookSettings.builder().build();
        }
        return objectMapper.convertValue(raw, OrgWebhookSettings.class);
    }

    private OrgWebhookSettingsResponse toResponse(OrgWebhookSettings settings) {
        return OrgWebhookSettingsResponse.builder()
                .allowOpenWebhooks(settings.isAllowOpenWebhooks())
                .build();
    }
}
