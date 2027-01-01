package com.app.common.model.trigger;

/**
 * How inbound webhook events are authenticated before triggering a workflow.
 */
public enum WebhookVerificationMode {
    /**
     * Historical unverified delivery mode; retained for version/history compatibility but denied at ingress and authoring.
     */
    NONE,
    /** Shared secret sent in a named HTTP header. */
    HEADER_SECRET,
    /** HMAC-SHA256 signature in a named HTTP header. */
    HMAC_SHA256,
    /** Bearer-token GET-only challenge handshake; never executes a workflow. */
    CHALLENGE
}
