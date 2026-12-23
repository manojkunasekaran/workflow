package com.app.api.service.mcp;

import com.app.api.config.properties.WorkflowMcpProperties;
import com.app.api.context.AuthContext;
import com.app.capability.mcp.transport.McpStdioPolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * STDIO MCP transport is permitted only when the platform enables it by configuration and the
 * current caller is a platform administrator. Requests without an authenticated caller (for example
 * background workflow runs) are refused.
 */
@Component
@RequiredArgsConstructor
public class ApiMcpStdioPolicy implements McpStdioPolicy {

    private final WorkflowMcpProperties properties;

    @Override
    public boolean isStdioPermitted() {
        return properties.isStdioEnabled() && AuthContext.isPlatformAdmin();
    }
}
