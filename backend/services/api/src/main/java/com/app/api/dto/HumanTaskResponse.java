package com.app.api.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.util.Map;

/**
 * Request body for responding to a human task.
 */
@Data
@JsonIgnoreProperties({"respondedBy"}) // legacy client claim is ignored, never trusted or persisted
public class HumanTaskResponse {
    /**
     * Which action was selected (must match an action ID from the task's configured
     * actions)
     */
    private String actionId;

    /** Compatibility detection only: nonempty unclassified payload is rejected. */
    private Map<String, Object> formData;
}
