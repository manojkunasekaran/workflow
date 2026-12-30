package com.app.api.config;

import com.app.api.context.OrganizationContext;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import jakarta.servlet.FilterChain;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class McpServerContainmentTest {

    @Test
    void exactAndNestedMappingsMatchWithoutConfigurableAlias() {
        var registration = new McpServerAuthConfig().mcpServerAuthFilter();
        assertEquals(Set.of("/mcp", "/mcp/*"), Set.copyOf(registration.getUrlPatterns()));
        assertTrue(registration.isEnabled());
    }

    @Test
    void allMethodsAndCallerClaimsReceiveSameResponseWithoutDispatchOrTenantLeak() throws Exception {
        var filter = new McpServerAuthFilter();
        var chain = mock(FilterChain.class);
        try {
            for (String method : Set.of("GET", "POST", "DELETE", "OPTIONS", "PUT", "PATCH")) {
                for (String path : Set.of("/mcp", "/mcp/session")) {
                    for (String token : Set.of("", "Bearer synthetic-token-a", "Bearer synthetic-token-b")) {
                        OrganizationContext.setOrganizationId("ambient-org-b");
                        var request = new MockHttpServletRequest(method, "/rest" + path);
                        request.setContextPath("/rest");
                        request.setServletPath(path);
                        request.addHeader("Authorization", token);
                        request.addHeader("X-Organization-Id", "spoofed-org-a");
                        request.setContent("{\"method\":\"tools/list\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        var response = new MockHttpServletResponse();

                        filter.doFilter(request, response, chain);

                        assertEquals(503, response.getStatus());
                        assertEquals("no-store", response.getHeader("Cache-Control"));
                        assertEquals("{\"message\":\"MCP inbound server is temporarily unavailable\"}",
                                response.getContentAsString());
                    }
                }
            }
            verifyNoInteractions(chain);
        } finally {
            OrganizationContext.clear();
        }
    }
}
