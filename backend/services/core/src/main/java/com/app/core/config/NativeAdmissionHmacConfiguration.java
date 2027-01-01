package com.app.core.config;

import com.app.crypto.payload.MountedAdmissionHmacKey;
import com.app.crypto.payload.MountedPayloadKeyRing;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;

/**
 * Core-only optional stable admission HMAC inventory. Provisioning does not
 * activate dispatch or grant payload access. The independent activation guard
 * remains in force while source drain, stable identity and audit policy are
 * unresolved.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "workflow.native-dispatch.admission-hmac", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(NativeAdmissionHmacConfiguration.Properties.class)
public class NativeAdmissionHmacConfiguration {

    @ConfigurationProperties(prefix = "workflow.native-dispatch.admission-hmac", ignoreUnknownFields = false)
    public record Properties(boolean enabled, String version, String file) {
        @Override public String toString() { return "NativeAdmissionHmacProperties[redacted]"; }
    }

    @Bean(destroyMethod = "close")
    MountedAdmissionHmacKey nativeAdmissionHmacKey(Properties properties,
                                                  ObjectProvider<MountedPayloadKeyRing> payloadKeys) {
        MountedAdmissionHmacKey admissionKey = null;
        try {
            admissionKey = MountedAdmissionHmacKey.load(properties.version(), Path.of(properties.file()));
            var payloadRing = payloadKeys.getIfAvailable();
            if (payloadRing != null && payloadRing.sharesMaterialWith(admissionKey))
                throw new IllegalStateException("Admission HMAC and payload key material must differ");
            return admissionKey;
        } catch (Exception invalid) {
            if (admissionKey != null) admissionKey.close();
            throw new IllegalStateException("Managed native admission HMAC inventory unavailable");
        }
    }
}
