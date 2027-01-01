package com.app.api.service.poll;

import lombok.Builder;
import lombok.Data;
import lombok.ToString;

/**
 * Internal transport result. A successful response is workflow runtime data, not audit evidence.
 * Failure diagnostics are a closed classification: never accept provider text or exceptions.
 */
@Data
@Builder
@ToString(onlyExplicitlyIncluded = true)
public class PollHttpResult {
    @ToString.Include
    private boolean success;
    @ToString.Include
    private int statusCode;
    @ToString.Include
    private long durationMs;

    // Used by successful poll detection and subscription ID extraction, not by failure history.
    private Object body;
    private String rawBody;
    @ToString.Include
    private FailureReason failureReason;

    /** True when the server returned 304 Not Modified. */
    @Builder.Default
    @ToString.Include
    private boolean notModified = false;
    /** ETag from the response, when present. This is runtime state, not audit metadata. */
    private String etag;

    public enum FailureReason {
        URL_REQUIRED("Poll HTTP URL is required"),
        UNBOUND_CREDENTIAL("Saved credentials require a destination-bound connector"),
        DESTINATION_DENIED("Outbound destination is not allowed"),
        HTTP_STATUS("HTTP request failed"),
        NETWORK_FAILURE("Network request failed"),
        REQUEST_FAILURE("HTTP request failed");

        private final String message;

        FailureReason(String message) {
            this.message = message;
        }
    }

    /**
     * The only failure diagnostic passed to legacy history and preview DTOs.
     * Numeric HTTP status is bounded to the protocol range; no arbitrary message is accepted.
     */
    public String getError() {
        if (success) {
            return null;
        }
        if (statusCode >= 100 && statusCode <= 599 && (statusCode < 200 || statusCode >= 300)) {
            return "HTTP " + statusCode;
        }
        return failureReason == null ? FailureReason.REQUEST_FAILURE.message : failureReason.message;
    }
}
