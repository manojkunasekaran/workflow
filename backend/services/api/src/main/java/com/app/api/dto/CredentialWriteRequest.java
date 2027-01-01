package com.app.api.dto;

import com.app.common.entity.CredentialScope;
import com.app.common.entity.McpTransport;

import java.util.List;
import java.util.Map;

/** Client-writable fields only. ID is accepted solely to reject attempts to supply one. */
public record CredentialWriteRequest(
        String id,
        String name,
        String type,
        String connectorId,
        CredentialScope credentialScope,
        Map<String, String> credentials,
        String mcpServerUrl,
        String mcpEndpointPath,
        McpTransport mcpTransport,
        String mcpStdioCommand,
        List<String> mcpStdioArgs
) {
    @Override
    public String toString() {
        return "CredentialWriteRequest[redacted]";
    }
}
