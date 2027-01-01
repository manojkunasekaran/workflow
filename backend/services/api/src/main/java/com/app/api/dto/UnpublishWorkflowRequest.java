package com.app.api.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import java.time.Instant;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class UnpublishWorkflowRequest {

    @Size(max = 500, message = "note must not exceed 500 characters")
    private String note;

    /** Exact observed source revision required for guarded MANUAL unpublish only. */
    private Integer expectedDraftVersion;
    private Integer expectedPublishedVersion;
    private Instant expectedUpdatedAt;
}
