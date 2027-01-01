package com.app.api.dto;

import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class OrgWebhookSettingsResponse {
    /** Effective runtime policy: false until secure unsigned admission exists. */
    private boolean allowOpenWebhooks;
    private boolean configuredAllowOpenWebhooks;
    private boolean openWebhooksAvailable;
    private String openWebhooksUnavailableReason;
}
