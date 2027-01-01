package com.app.api.service.mcp;

import org.springframework.stereotype.Service;

/**
 * Inbound MCP lifecycle is intentionally disabled until verified tenant identity,
 * transport/catalog isolation and safe invocation are available.
 *
 * Workflow publication and org settings still persist their desired registration
 * metadata. Refresh is not a public transport readiness signal and never scans
 * organizations, constructs an SDK server, or registers tools.
 */
@Service
public class McpStreamableServerService {

    public void onApplicationReady() {
        // No public SDK server is started.
    }

    public void shutdown() {
        // No public SDK server is running.
    }

    public void refreshTools() {
        // Preserve callers' lifecycle contract without exposing a global catalog.
    }
}
