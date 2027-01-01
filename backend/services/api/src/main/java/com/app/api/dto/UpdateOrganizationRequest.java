package com.app.api.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

import java.util.Map;

/**
 * Request payload for renaming an organization. Settings are accepted only for explicit rejection of legacy clients.
 */
@Data
public class UpdateOrganizationRequest {
    @NotBlank
    private String name;
    /** Generic settings replacement is forbidden; use typed settings APIs. */
    private Map<String, Object> settings;
}
