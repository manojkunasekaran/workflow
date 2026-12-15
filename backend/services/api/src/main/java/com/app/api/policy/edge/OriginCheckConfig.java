package com.app.api.policy.edge;

import com.app.api.config.AuthProperties;
import com.app.api.config.properties.WorkflowSecurityProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * Registers the Origin check. It runs after the rate limiter ({@code HIGHEST_PRECEDENCE + 5}) so floods are
 * rejected first, and before the session filter ({@code HIGHEST_PRECEDENCE + 10}) so forged requests never
 * reach session lookups.
 */
@Configuration
public class OriginCheckConfig {

    @Bean
    public FilterRegistrationBean<OriginCheckFilter> originCheckFilter(
            WorkflowSecurityProperties security, AuthProperties auth, ObjectMapper objectMapper) {
        OriginCheckFilter filter = new OriginCheckFilter(
                security.isEnabled(),
                auth.getSessionCookieName(),
                security.getAllowedOrigins(),
                objectMapper);
        FilterRegistrationBean<OriginCheckFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 8);
        return registration;
    }
}
