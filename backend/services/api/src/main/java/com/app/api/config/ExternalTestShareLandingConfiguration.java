package com.app.api.config;

import com.app.api.config.properties.ExternalTestShareLandingProperties;
import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.api.policy.ratelimit.RateLimitKeyType;
import com.app.api.policy.ratelimit.RateLimitPolicyResolver;
import com.app.api.policy.ratelimit.RateLimitProperties;
import com.app.persistence.admission.ExternalTestFormLandingReader;
import com.mongodb.ClientSessionOptions;
import com.mongodb.client.MongoClient;
import org.bson.Document;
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

import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Set;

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

    /**
     * Same Spring-managed database and client as application persistence. A session
     * from the actual MongoDatabaseFactory must work on the supplied MongoClient;
     * the driver rejects a session created by another client. Only read-only ping.
     */
    static String verifySameMongo(MongoClient client, MongoDatabaseFactory factory) {
        try {
            String database = factory.getMongoDatabase().getName();
            if (database == null || database.isBlank()) throw unavailable();
            try (var session = factory.getSession(ClientSessionOptions.builder().build())) {
                var reply = client.getDatabase(database).runCommand(session, new Document("ping", 1));
                if (!(reply.get("ok") instanceof Number ok) || ok.doubleValue() != 1.0) throw unavailable();
            }
            return database;
        } catch (RuntimeException failed) {
            throw unavailable();
        }
    }

    /** Read at most one canonical padded Base64 line (32 key bytes, optional final LF). */
    static byte[] readStableAuditKey(String configuredFile) {
        byte[] raw = null, encoded = null, decoded = null, canonical = null;
        try {
            if (configuredFile == null || configuredFile.isBlank()) throw unavailable();
            Path path = Path.of(configuredFile);
            if (!path.isAbsolute()) throw unavailable();
            // Kubernetes/projected container secrets commonly use symlinks. Resolve
            // the operator-controlled mount once, then open only its final regular
            // target without following a replacement symlink. The deployment must
            // protect the mount and all parent directories from untrusted writes.
            Path target = path.toRealPath();
            requirePrivateSecret(target);
            try (var channel = Files.newByteChannel(target, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
                 var input = Channels.newInputStream(channel)) {
                raw = input.readNBytes(46);
            }
            requirePrivateSecret(target);
            int size = raw.length;
            if (size == 45 && raw[44] == '\n') size--;
            if (size != 44) throw unavailable();
            encoded = Arrays.copyOf(raw, size);
            decoded = Base64.getDecoder().decode(encoded);
            canonical = Base64.getEncoder().encode(decoded);
            if (decoded.length != 32 || !MessageDigest.isEqual(encoded, canonical)) throw unavailable();
            boolean nonRepeated = false;
            for (int i = 1; i < decoded.length; i++) if (decoded[i] != decoded[0]) nonRepeated = true;
            if (!nonRepeated) throw unavailable();
            byte[] result = decoded;
            decoded = null; // caller owns and clears this array after the reader clones its key
            return result;
        } catch (IOException | RuntimeException failed) {
            // Never include a key, path or provider exception in startup diagnostics.
            throw unavailable();
        } finally {
            clear(raw); clear(encoded); clear(decoded); clear(canonical);
        }
    }

    private static void requirePrivateSecret(Path target) throws IOException {
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) throw unavailable();
        var permissions = Files.getPosixFilePermissions(target, LinkOption.NOFOLLOW_LINKS);
        // Permit owner read and optional owner write; optional read-only application
        // group (e.g. fsGroup). No execute, group write or other-user permissions.
        var allowed = Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.GROUP_READ);
        if (!permissions.contains(PosixFilePermission.OWNER_READ) || !allowed.containsAll(permissions))
            throw unavailable();
    }

    private static void clear(byte[] bytes) { if (bytes != null) Arrays.fill(bytes, (byte) 0); }
    private static IllegalStateException unavailable() {
        return new IllegalStateException("External TEST form landing configuration unavailable");
    }
}
