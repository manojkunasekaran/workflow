package com.app.api.config.properties;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * MCP client settings. STDIO servers start a local process on the API host, so the transport is
 * disabled by default and is also limited to platform administrators (see ApiMcpStdioPolicy).
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "workflow.mcp")
public class WorkflowMcpProperties {

    /**
     * Allow MCP servers that run as a local STDIO process. Default false (fail closed).
     * Even when true, only platform administrators may create or use such servers.
     */
    private boolean stdioEnabled = false;
}
