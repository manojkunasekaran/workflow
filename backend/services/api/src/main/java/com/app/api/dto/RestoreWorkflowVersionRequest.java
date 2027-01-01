package com.app.api.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class RestoreWorkflowVersionRequest {

    @Builder.Default
    private Boolean publish = false;

    @Size(max = 500, message = "changeNote must not exceed 500 characters")
    private String changeNote;
}
