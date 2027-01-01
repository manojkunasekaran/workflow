package com.app.api.config;

import com.app.api.config.properties.WorkflowSecurityProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

import java.util.List;

/**
 * CORS for the API. Same-origin traffic through the Nginx proxy needs no CORS at all, so by default no
 * cross-origin origin is allowed and no credentials are shared.
 *
 * <p>Origins come from {@code workflow.security.cors.allowed-origins} as exact values (scheme, host and port).
 * Credentials are allowed only when at least one origin is listed. A wildcard is refused at startup because it
 * combined with credentials lets any site read authenticated responses.
 */
@Configuration
public class WebConfig {

    @Bean
    public FilterRegistrationBean<CorsFilter> corsFilterRegistrationBean(WorkflowSecurityProperties security) {
        List<String> origins = security.getCors().getAllowedOrigins();
        for (String origin : origins) {
            if (origin == null || origin.contains("*") || !(origin.startsWith("https://") || origin.startsWith("http://"))) {
                throw new IllegalArgumentException(
                        "workflow.security.cors.allowed-origins must list exact http(s) origins, without wildcards: " + origin);
            }
        }

        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(origins);
        config.setAllowedMethods(List.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("Content-Type", "Accept", "Authorization", "X-Requested-With"));
        config.setAllowCredentials(!origins.isEmpty());
        config.setMaxAge(600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        // External TEST bearer transport is strictly same-origin even if other API
        // origins are allowlisted. Register this specific path before the catch-all.
        source.registerCorsConfiguration(ExternalTestShareTransportFilter.PREFIX + "/**", new CorsConfiguration());
        source.registerCorsConfiguration("/**", config);

        FilterRegistrationBean<CorsFilter> bean = new FilterRegistrationBean<>(new CorsFilter(source));
        // Dedicated external landing transport at HIGHEST_PRECEDENCE denies preflight
        // and cross-origin requests before generic CORS. Still ahead of rate/origin/session.
        bean.setOrder(Ordered.HIGHEST_PRECEDENCE + 1);
        // With no listed origin the filter is not registered. Spring's CorsFilter rejects every request whose Origin
        // differs from the server's view of its own URL, which can include same-origin traffic behind a TLS proxy.
        // Without it, cross-origin browsers still get no Access-Control-Allow-Origin, so they cannot read responses.
        bean.setEnabled(!origins.isEmpty());
        return bean;
    }
}
