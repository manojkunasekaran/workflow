package com.app.common.model.settings;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Organization-level webhook security policy.
 *
 * <p>When {@code allowOpenWebhooks} is false (the default), workflows may not use
 * {@code WebhookVerificationMode.NONE}. Only organization administrators may change it.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OrgWebhookSettings {

    /** Permits webhooks without verification. Off by default. */
    @Builder.Default
    private boolean allowOpenWebhooks = false;
}
