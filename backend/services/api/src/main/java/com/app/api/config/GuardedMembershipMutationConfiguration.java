package com.app.api.config;

import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.api.policy.ratelimit.RateLimitProperties;
import com.app.persistence.admission.GuardedOrganizationMembershipWriter;
import com.mongodb.client.MongoClient;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.web.exchanges.HttpExchangeRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.data.mongodb.MongoDatabaseFactory;

import java.util.Arrays;

/** Explicit operator cutover only. No automatic READY, DDL, generated key or fall-through writer. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "workflow.api.guarded-membership", name = "enabled", havingValue = "true")
public class GuardedMembershipMutationConfiguration {
    @Bean
    public GuardedOrganizationMembershipWriter guardedOrganizationMembershipWriter(
            MongoClient client, MongoDatabaseFactory factory, WorkflowApiProperties workflow,
            AuthProperties auth, WorkflowSecurityProperties security, RateLimitProperties rateLimits,
            Environment environment, ObjectProvider<HttpExchangeRepository> exchanges,
            @Value("${workflow.api.guarded-membership.audit-hmac-key-file:}") String configuredFile) {
        if (workflow.getSourceWriterMode() != WorkflowApiProperties.SourceWriterMode.DURABLE_REQUIRED
                || !auth.isOauthSignInAvailable() || auth.getCookie() == null || !auth.getCookie().isSecure()
                || !security.isEnabled() || !rateLimits.isEnabled() || !rateLimits.isIpGlobalEnabled()
                || environment.getProperty("spring.mvc.log-request-details", Boolean.class, false)
                || environment.getProperty("server.tomcat.accesslog.enabled", Boolean.class, false)
                || exchanges.getIfAvailable() != null
                || LoggerFactory.getLogger("org.springframework.web").isDebugEnabled()
                || LoggerFactory.getLogger("org.mongodb.driver.protocol.command").isDebugEnabled()) {
            throw new IllegalStateException("Guarded membership writer configuration unavailable");
        }
        byte[] key = AuditRuntimeBinding.readStableAuditKey(configuredFile);
        try {
            return new GuardedOrganizationMembershipWriter(client, AuditRuntimeBinding.verifySameMongo(client, factory), key);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }
}
