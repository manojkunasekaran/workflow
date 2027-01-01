package com.app.api.config;

import com.app.api.config.properties.ExternalTestShareLandingProperties;
import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.api.policy.ratelimit.RateLimitKeyType;
import com.app.api.policy.ratelimit.RateLimitPolicyResolver;
import com.app.api.policy.ratelimit.RateLimitProperties;
import com.app.persistence.admission.ExternalTestFormLandingReader;
import com.mongodb.client.MongoClient;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.web.exchanges.HttpExchangeRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.data.mongodb.MongoDatabaseFactory;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;

/**
 * Explicit default-off boundary. No generated fallback key, no credential AES key
 * reuse, no source readiness/DDL provisioning, no execution route.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "workflow.test-share.external-landing", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(ExternalTestShareLandingProperties.class)
public class ExternalTestShareLandingConfiguration {

    @Bean
    public ExternalTestFormLandingReader externalTestFormLandingReader(
            MongoClient client, MongoDatabaseFactory databaseFactory, ExternalTestShareLandingProperties properties,
            AuthProperties auth, WorkflowSecurityProperties security, RateLimitProperties rateLimits,
            RateLimitPolicyResolver resolver, Environment environment,
            ObjectProvider<HttpExchangeRepository> exchangeRepository) {
        validateSecurity(auth, security, rateLimits, resolver, environment, exchangeRepository);
        // Fail at startup for malformed public origin, not on the first request.
        new ExternalTestShareTransportFilter(properties.getPublicOrigin());
        byte[] key = readStableAuditKey(properties.getAuditHmacKeyFile());
        try {
            String database = verifySameMongo(client, databaseFactory);
            return new ExternalTestFormLandingReader(client, database, key);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    @Bean
    public FilterRegistrationBean<ExternalTestShareTransportFilter> externalTestShareTransportFilter(
            ExternalTestShareLandingProperties properties) {
        var registration = new FilterRegistrationBean<>(
                new ExternalTestShareTransportFilter(properties.getPublicOrigin()));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }

    private static void validateSecurity(AuthProperties auth, WorkflowSecurityProperties security,
                                         RateLimitProperties rateLimits, RateLimitPolicyResolver resolver,
                                         Environment environment, ObjectProvider<HttpExchangeRepository> exchanges) {
        if (!auth.isOauthSignInAvailable() || auth.getCookie() == null || !auth.getCookie().isSecure()
                || !security.isEnabled() || !rateLimits.isEnabled() || !rateLimits.isIpGlobalEnabled()
                || environment.getProperty("spring.mvc.log-request-details", Boolean.class, false)
                || environment.getProperty("server.tomcat.accesslog.enabled", Boolean.class, false)
                || exchanges.getIfAvailable() != null
                || LoggerFactory.getLogger("org.springframework.web").isDebugEnabled()
                || LoggerFactory.getLogger("org.apache.coyote").isDebugEnabled()
                || LoggerFactory.getLogger("org.mongodb.driver.protocol.command").isDebugEnabled())
            throw unavailable();
        var rule = resolver.resolveForPath(ExternalTestShareTransportFilter.PREFIX + "/probe").orElseThrow(
                ExternalTestShareLandingConfiguration::unavailable);
        if (!"test-share-landing".equals(rule.getName())
                || rule.getKeyType() != RateLimitKeyType.CLIENT_IP
                || !List.of(ExternalTestShareTransportFilter.PREFIX + "/**").equals(rule.getPathPatterns())
                || rule.getCapacity() < 1 || rule.getCapacity() > 60
                || rule.getRefillTokens() < 1 || rule.getRefillTokens() > 60
                || rule.getRefillPeriod() == null || rule.getRefillPeriod().compareTo(Duration.ofMinutes(1)) < 0)
            throw unavailable();
    }

    // Keep the existing configuration tests and fixed failure contract at this boundary.
    static String verifySameMongo(MongoClient client, MongoDatabaseFactory factory) {
        try { return AuditRuntimeBinding.verifySameMongo(client, factory); }
        catch (RuntimeException failed) { throw unavailable(); }
    }

    static byte[] readStableAuditKey(String configuredFile) {
        try { return AuditRuntimeBinding.readStableAuditKey(configuredFile); }
        catch (RuntimeException failed) { throw unavailable(); }
    }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("External TEST form landing configuration unavailable");
    }
}
