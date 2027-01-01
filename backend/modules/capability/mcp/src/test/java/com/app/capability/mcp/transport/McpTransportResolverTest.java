package com.app.capability.mcp.transport;

import com.app.common.entity.IntegrationCredential;
import com.app.common.entity.McpTransport;
import com.app.common.exception.AccessDeniedException;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertThrows;

class McpTransportResolverTest {

    @Test
    void resolve_stdioIsRefusedBeforeAnyProcessIsStartedWhenPolicyDenies() {
        McpTransportResolver resolver = new McpTransportResolver(() -> false);

        IntegrationCredential credential = new IntegrationCredential();
        credential.setMcpTransport(McpTransport.STDIO);
        credential.setMcpStdioCommand("sh");

        assertThrows(AccessDeniedException.class, () -> resolver.resolve(credential, Map.of()));
    }
}
