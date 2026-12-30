package com.app.api.config;

import org.springframework.context.annotation.Configuration;

/**
 * Inbound SDK transport intentionally has no servlet/provider beans registered.
 * A tenant's persisted endpoint preference must never become a servlet mapping.
 * Restore only after verified principal, session and catalog isolation are proven.
 */
@Configuration
public class McpStreamableHttpConfig {
}
