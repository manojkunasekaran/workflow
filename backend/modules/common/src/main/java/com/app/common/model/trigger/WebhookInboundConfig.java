package com.app.common.model.trigger;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * Shared inbound settings for passive {@link WebhookConfig} and managed
 * webhook triggers (passive and subscribe delivery modes).
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class WebhookInboundConfig {

    /** New and unset webhooks are verified with HMAC; historical NONE configurations are retained but not executable. */
    @Builder.Default
    private WebhookVerificationMode verificationMode = WebhookVerificationMode.HMAC_SHA256;

    /** Header name for {@link WebhookVerificationMode#HEADER_SECRET} or signature header for HMAC. */
    private String headerName;

    /**
     * Optional header carrying a Unix epoch-seconds timestamp for HMAC. When set, the signature
     * must cover {@code timestamp + "." + body} and the timestamp must lie within the configured
     * replay tolerance. When blank, the signature covers the body only (legacy scheme).
     */
    private String timestampHeaderName;

    /** Optional user-provided secret; platform may also store an encrypted secret on registration. */
    private String secret;

    /** JsonPath to extract a stable event id for deduplication. */
    private String eventIdPath;

    /** Optional JsonPath to extract workflow input payload from the inbound body. */
    private String payloadPath;

    @Builder.Default
    private boolean ignoreDuplicates = true;

    /** Exact query parameter name for GET-only challenge handshake (maximum 256 UTF-8 bytes). */
    private String challengeQueryParam;

    /** Optional JSON response field (maximum 256 UTF-8 bytes); blank uses plain text. Not a body template. */
    private String challengeResponseField;

    /** User id (hex) who accepted open (NONE) delivery. Set server-side only. */
    private String openAcceptedBy;

    /** When open (NONE) delivery was accepted. Set server-side only. */
    private Instant openAcceptedAt;

    /**
     * Mode to enforce. A missing mode fails closed to HMAC rather than open delivery.
     * Not a bean property (no {@code get} prefix), so Jackson does not serialize it.
     */
    public WebhookVerificationMode effectiveVerificationMode() {
        return verificationMode != null ? verificationMode : WebhookVerificationMode.HMAC_SHA256;
    }
}
