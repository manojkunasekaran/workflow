package com.app.api.policy.ratelimit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.app.api.config.AuthProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

import java.time.Clock;

/**
 * Wires the policy-layer rate limiter. The filter runs before the session filter
 * ({@code HIGHEST_PRECEDENCE + 10}) so abusive traffic is rejected before any session or database lookup.
 */
@Configuration
@EnableConfigurationProperties({RateLimitProperties.class, LoginAttemptProperties.class})
public class RateLimitConfig {

    @Bean
    public RateLimitPolicyResolver rateLimitPolicyResolver(RateLimitProperties properties) {
        return new PropertiesRateLimitPolicyResolver(properties);
    }

    @Bean
    public RateLimiter rateLimiter(RateLimitPolicyResolver resolver, RateLimitProperties properties) {
        return new Bucket4jRateLimiter(resolver, properties.getMaxTrackedKeys(), properties.getIdleEviction());
    }

    /** Lockout building block for a future credential login. Not wired to any controller yet. */
    @Bean
    public LoginAttemptTracker loginAttemptTracker(LoginAttemptProperties properties) {
        return new InMemoryLoginAttemptTracker(properties, Clock.systemUTC());
    }

    @Bean
    public FilterRegistrationBean<RateLimitFilter> rateLimitFilter(
            RateLimitProperties properties, RateLimitPolicyResolver resolver, RateLimiter limiter,
            ObjectMapper objectMapper, ObjectProvider<MeterRegistry> meterRegistry,
            AuthProperties authProperties) {
        // The origin filter, session resolver and rate limiter share one
        // effective mode-specific authentication cookie name.
        properties.setSessionCookieName(authProperties.getSessionCookieName());
        RateLimitFilter filter = new RateLimitFilter(
                properties, resolver, limiter, objectMapper, meterRegistry.getIfAvailable());
        FilterRegistrationBean<RateLimitFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 5);
        return registration;
    }
}
