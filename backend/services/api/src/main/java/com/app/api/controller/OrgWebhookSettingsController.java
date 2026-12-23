package com.app.api.controller;

import com.app.api.dto.OrgWebhookSettingsResponse;
import com.app.api.dto.OrgWebhookSettingsUpdateRequest;
import com.app.api.service.organization.OrganizationAdminAccess;
import com.app.api.service.settings.OrgWebhookSettingsService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Organization webhook security policy. Reads are open to members; changes are restricted to
 * organization administrators and platform administrators.
 */
@RestController
@RequestMapping("/settings/org-webhooks")
@RequiredArgsConstructor
public class OrgWebhookSettingsController {

    private final OrgWebhookSettingsService orgWebhookSettingsService;
    private final OrganizationAdminAccess orgAdminAccess;

    @GetMapping
    public OrgWebhookSettingsResponse getSettings() {
        return orgWebhookSettingsService.getSettings();
    }

    @PutMapping
    public OrgWebhookSettingsResponse updateSettings(@RequestBody OrgWebhookSettingsUpdateRequest request) {
        orgAdminAccess.requireOrgAdmin();
        return orgWebhookSettingsService.updateSettings(request);
    }
}
