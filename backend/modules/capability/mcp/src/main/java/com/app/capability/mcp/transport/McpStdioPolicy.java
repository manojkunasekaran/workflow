package com.app.capability.mcp.transport;

/**
 * Decides whether an MCP server may be started as a local STDIO process on this host.
 *
 * <p>A STDIO server runs an arbitrary command with the privileges of the API or worker process, so it is
 * denied unless an implementation explicitly permits it for the current caller. The default bean in
 * {@code McpClientAutoConfiguration} denies everything; the API replaces it with a policy that requires
 * the {@code workflow.mcp.stdio-enabled} flag and a platform administrator.
 */
@FunctionalInterface
public interface McpStdioPolicy {

    /** @return {@code true} only when STDIO transport may be used for the current caller */
    boolean isStdioPermitted();
}
