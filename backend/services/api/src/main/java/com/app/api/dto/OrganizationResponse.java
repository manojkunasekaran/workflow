package com.app.api.dto;

import lombok.Builder;
import lombok.Value;

import java.time.Instant;

@Value
@Builder
public class OrganizationResponse {
    String id;
    String name;
    Long memberCount;
    Long workflowCount;
    Instant createdAt;
}
