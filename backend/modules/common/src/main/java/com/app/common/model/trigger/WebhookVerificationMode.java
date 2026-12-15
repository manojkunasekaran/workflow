package com.app.common.model.trigger;

/**
 * How inbound webhook events are authenticated before triggering a workflow.
 */
public enum WebhookVerificationMode {
    /**
     * No verification. Explicit opt-in: requires the organization setting allowOpenWebhooks and a
     * recorded acceptance on the workflow. Still reachable only through the callback token.
     */
    NONE,
    /** Shared secret sent in a named HTTP header. */
    HEADER_SECRET,
    /** HMAC-SHA256 signature in a named HTTP header. */
    HMAC_SHA256,
    /** Challenge/response handshake (typically GET with echo query param). */
    CHALLENGE
}
