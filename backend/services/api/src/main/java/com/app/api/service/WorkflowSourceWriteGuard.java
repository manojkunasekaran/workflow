package com.app.api.service;

import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.exception.WorkflowSourceWriterUnavailableException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Denial-only migration interlock shared by legacy workflow and registration
 * source writers. LEGACY preserves existing behavior. DURABLE_REQUIRED (or
 * missing/unknown mode) never enables a durable writer or an authority fence.
 */
@Component
@RequiredArgsConstructor
public class WorkflowSourceWriteGuard {
    private final WorkflowApiProperties properties;

    public void requireLegacyWrites() {
        if (!properties.legacySourceWritesAvailable()) throw new WorkflowSourceWriterUnavailableException();
    }
}
