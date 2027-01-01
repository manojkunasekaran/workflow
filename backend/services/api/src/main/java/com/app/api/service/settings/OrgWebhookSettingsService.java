package com.app.api.service.settings;

import com.app.api.service.WorkflowSourceWriteGuard;
import com.app.api.dto.OrgWebhookSettingsResponse;
import com.app.api.dto.OrgWebhookSettingsUpdateRequest;
import com.app.api.service.organization.OrganizationAccess;
import com.app.common.entity.Organization;
import com.app.common.exception.ValidationException;
import com.app.common.model.settings.OrgWebhookSettings;
import com.app.persistence.repository.OrganizationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Map;

/**
 * Organization webhook policy, stored under {@code Organization.settings.webhooks}
 * (the same pattern as appearance and MCP settings).
 */
@Service
@RequiredArgsConstructor
public class OrgWebhookSettingsService {

    static final String SETTINGS_KEY = "webhooks";

    private final OrganizationRepository organizationRepository;
    private final OrganizationAccess organizationAccess;
    private final WorkflowSourceWriteGuard sourceWriteGuard;

    public OrgWebhookSettingsResponse getSettings() {
        return toResponse(load(organizationAccess.requireOrganization()));
    }

    /** Authorization (organization administrator) is enforced by the calling controller. */
    public OrgWebhookSettingsResponse updateSettings(OrgWebhookSettingsUpdateRequest request) {
        sourceWriteGuard.requireLegacyWrites();
        if (request.getAllowOpenWebhooks() == null) {
            throw new ValidationException("allowOpenWebhooks is required");
        }
        if (Boolean.TRUE.equals(request.getAllowOpenWebhooks())) {
            throw new ValidationException("Unsigned webhook delivery is unavailable. Choose a verified webhook mode.");
        }
        Organization org = organizationAccess.requireOrganization();
        OrgWebhookSettings settings = load(org);
        settings.setAllowOpenWebhooks(request.getAllowOpenWebhooks());

        Long revision = org.getSettingsRevision();
        long next = OrganizationSettingsRevision.next(revision);
        Instant now = Instant.now();
        OrganizationSettingsRevision.requireUpdated(org.getSettings() == null
                ? organizationRepository.initializeWebhookSettings(org.getId(), revision, settings, next, now)
                : organizationRepository.compareAndSetWebhookSettings(org.getId(), revision, settings, next, now));
        return toResponse(settings);
    }

    /**
     * Used on the public inbound path, where no organization context exists.
     * Unknown organizations are treated as not allowing open webhooks.
     */
    public boolean isOpenWebhooksAllowed(String organizationId) {
        // Saved preference retained for administration, never runtime authority
        // to admit an unsigned execution in the current release.
        return false;
    }

    private OrgWebhookSettings load(Organization org) {
        Object raw = org.getSettings() != null ? org.getSettings().get(SETTINGS_KEY) : null;
        // Malformed/string-coerced flags must never enable unauthenticated webhooks.
        boolean allowed = raw instanceof OrgWebhookSettings typed ? typed.isAllowOpenWebhooks()
                : raw instanceof Map<?, ?> map && Boolean.TRUE.equals(map.get("allowOpenWebhooks"));
        return OrgWebhookSettings.builder().allowOpenWebhooks(allowed).build();
    }

    private OrgWebhookSettingsResponse toResponse(OrgWebhookSettings settings) {
        return OrgWebhookSettingsResponse.builder()
                .allowOpenWebhooks(false)
                .configuredAllowOpenWebhooks(settings.isAllowOpenWebhooks())
                .openWebhooksAvailable(false)
                .openWebhooksUnavailableReason("Unsigned webhook delivery is unavailable. Choose a verified webhook mode.")
                .build();
    }
}
