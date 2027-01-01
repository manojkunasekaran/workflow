package com.app.core.config;

import com.app.crypto.payload.MountedPayloadKeyRing;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;
import java.util.List;

/**
 * Core-only, operator-opt-in key inventory. This merely provisions managed
 * key access: it never grants payload access, enables native dispatch, or
 * exposes a listener. The independent native activation guard still applies.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "workflow.native-dispatch.payload-keys", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(NativePayloadKeyConfiguration.Properties.class)
public class NativePayloadKeyConfiguration {

    @ConfigurationProperties(prefix = "workflow.native-dispatch.payload-keys", ignoreUnknownFields = false)
    public record Properties(boolean enabled, List<Tenant> tenants) {
        @Override public String toString() { return "NativePayloadKeyProperties[redacted]"; }
    }

    public record Tenant(String tenantId, String activeVersion, List<Version> versions) {
        @Override public String toString() { return "NativePayloadKeyTenant[redacted]"; }
    }

    public record Version(String version, String file) {
        @Override public String toString() { return "NativePayloadKeyVersion[redacted]"; }
    }

    @Bean(destroyMethod = "close")
    MountedPayloadKeyRing nativePayloadKeyRing(Properties properties) {
        try {
            if (properties.tenants() == null || properties.tenants().isEmpty() || properties.tenants().size() > 256
                    || properties.tenants().stream().anyMatch(tenant -> tenant == null || tenant.versions() == null
                    || tenant.versions().isEmpty() || tenant.versions().size() > 8)) {
                throw new IllegalArgumentException("Invalid key inventory size");
            }
            var inventory = properties.tenants().stream().map(tenant ->
                    new MountedPayloadKeyRing.TenantFiles(tenant.tenantId(), tenant.activeVersion(),
                            tenant.versions().stream().map(version ->
                                    new MountedPayloadKeyRing.VersionFile(version.version(), Path.of(version.file())))
                                    .toList())).toList();
            return MountedPayloadKeyRing.load(inventory);
        } catch (Exception invalid) {
            // Do not chain operator key file paths, secret/provider diagnostics or malformed values.
            throw new IllegalStateException("Managed native payload key inventory unavailable");
        }
    }
}
