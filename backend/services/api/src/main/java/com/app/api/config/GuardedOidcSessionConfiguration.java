package com.app.api.config;

import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.api.policy.ratelimit.RateLimitProperties;
import com.app.persistence.admission.GuardedOidcSessionWriter;
import com.mongodb.client.MongoClient;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.web.exchanges.HttpExchangeRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.data.mongodb.MongoDatabaseFactory;

/** Explicit restriction-only wiring. No startup preparation, DDL, or READY transition. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "workflow.api.guarded-oidc-session", name = "enabled", havingValue = "true")
public class GuardedOidcSessionConfiguration {
    @Bean
    public GuardedOidcSessionWriter guardedOidcSessionWriter(
            MongoClient client, MongoDatabaseFactory factory, WorkflowApiProperties workflow,
            AuthProperties auth, WorkflowSecurityProperties security, RateLimitProperties rateLimits,
            Environment environment, ObjectProvider<HttpExchangeRepository> exchanges) {
        if (workflow.getSourceWriterMode() != WorkflowApiProperties.SourceWriterMode.DURABLE_REQUIRED
                || !auth.isOauthSignInAvailable() || auth.getCookie() == null || !auth.getCookie().isSecure()
                || !security.isEnabled() || !rateLimits.isEnabled() || !rateLimits.isIpGlobalEnabled()
                || environment.getProperty("spring.mvc.log-request-details", Boolean.class, false)
                || environment.getProperty("server.tomcat.accesslog.enabled", Boolean.class, false)
                || exchanges.getIfAvailable() != null
                || LoggerFactory.getLogger("org.springframework.web").isDebugEnabled()
                || LoggerFactory.getLogger("org.mongodb.driver.protocol.command").isDebugEnabled()) {
            throw new IllegalStateException("OIDC session restriction configuration unavailable");
        }
        return new GuardedOidcSessionWriter(client, AuditRuntimeBinding.verifySameMongo(client, factory));
    }
}
