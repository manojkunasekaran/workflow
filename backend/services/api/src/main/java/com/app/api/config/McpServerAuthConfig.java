package com.app.api.config;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

@Configuration
public class McpServerAuthConfig {

    public static final String MCP_ENDPOINT = "/mcp";

    @Bean
    public FilterRegistrationBean<McpServerAuthFilter> mcpServerAuthFilter() {
        FilterRegistrationBean<McpServerAuthFilter> registration = new FilterRegistrationBean<>();
        registration.setFilter(new McpServerAuthFilter());
        registration.addUrlPatterns(MCP_ENDPOINT, MCP_ENDPOINT + "/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 9);
        return registration;
    }
}
