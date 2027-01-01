package com.app.api.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Temporary containment boundary. Until a verified MCP principal and tenant-scoped
 * SDK transport exist, no public request may reach discovery or invocation.
 */
public class McpServerAuthFilter extends OncePerRequestFilter {

    public static final String UNAVAILABLE_MESSAGE = "MCP inbound server is temporarily unavailable";

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws IOException {
        writeUnavailable(response);
    }

    static void writeUnavailable(HttpServletResponse response) throws IOException {
        // Do not parse bearer tokens, cookies, request bodies or caller-supplied tenant IDs.
        // The fixed response cannot disclose whether a token, organization or tool exists.
        response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"message\":\"" + UNAVAILABLE_MESSAGE + "\"}");
    }
}
