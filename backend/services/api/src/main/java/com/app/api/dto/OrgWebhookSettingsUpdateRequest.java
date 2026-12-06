package com.app.api.dto;

import lombok.Data;

@Data
public class OrgWebhookSettingsUpdateRequest {
    /** Required. Only organization administrators may change it. */
    private Boolean allowOpenWebhooks;
}
