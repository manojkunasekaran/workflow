package com.app.api.config.properties;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Security switches for server-side outbound requests (see OutboundUrlGuard).
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "workflow.security")
public class WorkflowSecurityProperties {

    /**
     * Allow outbound requests to loopback, link-local (including cloud metadata), private and other
     * non-routable addresses. Default false. Enable only for local development or an isolated network
     * that needs it, never for a deployment that accepts tenant-defined URLs.
     */
    private boolean allowPrivateOutbound = false;
}
