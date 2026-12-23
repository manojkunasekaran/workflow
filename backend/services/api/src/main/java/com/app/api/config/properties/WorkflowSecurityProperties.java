package com.app.api.config.properties;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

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

    /**
     * Enables the Origin check for cookie-authenticated unsafe requests (CSRF defence, OWASP ASVS V4).
     * Disable only in a local tool that deliberately sends no Origin header.
     */
    private boolean enabled = true;

    /**
     * Origins (scheme://host[:port]) that may send cookie-authenticated unsafe requests from a different site.
     * Same-origin requests through the Nginx proxy need no entry. Empty by default.
     */
    private List<String> allowedOrigins = new ArrayList<>();

    /** Cross-origin resource sharing. Empty by default, which means no cross-origin access at all. */
    private Cors cors = new Cors();

    @Data
    public static class Cors {
        /** Exact origins (scheme://host[:port]) allowed to call the API with credentials. No wildcards. */
        private List<String> allowedOrigins = new ArrayList<>();
    }
}
