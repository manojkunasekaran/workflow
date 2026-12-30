package com.app.api.config;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;

/**
 * Inbound SDK transport intentionally has no servlet/provider beans registered.
 * Only a fixed inert maintenance servlet exists. It guarantees the same generic
 * denial even in containers without a default/MVC servlet to invoke the filter.
 * A tenant's persisted endpoint preference must never become a servlet mapping.
 */
@Configuration
public class McpStreamableHttpConfig {

    @Bean
    public ServletRegistrationBean<HttpServlet> mcpMaintenanceServlet() {
        var servlet = new HttpServlet() {
            @Override
            protected void service(HttpServletRequest request, HttpServletResponse response)
                    throws IOException {
                McpServerAuthFilter.writeUnavailable(response);
            }
        };
        var registration = new ServletRegistrationBean<HttpServlet>(servlet,
                McpServerAuthConfig.MCP_ENDPOINT, McpServerAuthConfig.MCP_ENDPOINT + "/*");
        registration.setName("mcpMaintenanceServlet");
        registration.setLoadOnStartup(1);
        return registration;
    }
}
