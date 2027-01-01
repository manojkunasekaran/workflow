package com.app.api.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Closed browser-facing invalidation hint. Never carry task details or event payloads. */
public record ExecutionStreamUpdate(
        @JsonProperty("executionId") String executionId,
        @JsonProperty("status") String status) {
}
