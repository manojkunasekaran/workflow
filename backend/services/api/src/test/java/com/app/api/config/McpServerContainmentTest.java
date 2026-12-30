package com.app.api.config;

import com.app.api.context.OrganizationContext;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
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
    void realServletContainerBlocksIngressAndLeavesOrdinaryRouteReachable() throws Exception {
        var factory = new TomcatServletWebServerFactory(0);
        factory.setAddress(InetAddress.getByName("127.0.0.1"));
        factory.setContextPath("/rest");
        var registration = new McpServerAuthConfig().mcpServerAuthFilter();
        var server = factory.getWebServer(context -> {
            registration.onStartup(context);
            new McpStreamableHttpConfig().mcpMaintenanceServlet().onStartup(context);
            context.addServlet("ordinaryProbe", new HttpServlet() {
                @Override
                protected void doGet(HttpServletRequest request, HttpServletResponse response)
                        throws java.io.IOException {
                    response.getWriter().write("ordinary");
                }
            }).addMapping("/ordinary");
        });

        try (var client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build()) {
            server.start();
            String base = "http://127.0.0.1:" + server.getPort() + "/rest";
            for (String path : Set.of("/mcp", "/mcp/", "/mcp/session", "/mcp;param=test")) {
                for (String method : Set.of("GET", "POST", "DELETE", "OPTIONS")) {
                    var response = client.send(HttpRequest.newBuilder(URI.create(base + path))
                            .timeout(Duration.ofSeconds(5))
                            .header("Authorization", "Bearer synthetic-token")
                            .header("X-Organization-Id", "spoofed-org")
                            .method(method, HttpRequest.BodyPublishers.noBody()).build(),
                            HttpResponse.BodyHandlers.ofString());
                    assertEquals(503, response.statusCode(), method + " " + path);
                    assertEquals("{\"message\":\"MCP inbound server is temporarily unavailable\"}",
                            response.body());
                }
            }
            var ordinary = client.send(HttpRequest.newBuilder(URI.create(base + "/ordinary"))
                    .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, ordinary.statusCode());
            assertEquals("ordinary", ordinary.body());

            var legacy = client.send(HttpRequest.newBuilder(URI.create(base + "/legacy-mcp"))
                    .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(404, legacy.statusCode());
        } finally {
            server.stop();
        }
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
