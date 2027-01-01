package com.app.core.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Explicit fail-closed activation gate. Native dispatch remains disabled until
 * managed classified key/access/retention policy and whole-path migration exist.
 * Enabling this property today must not start a partially authorized listener.
 */
@Component
public final class NativeDispatchActivationGuard {
    public NativeDispatchActivationGuard(@Value("${workflow.native-dispatch.enabled:false}") boolean enabled) {
        if(enabled)throw new IllegalStateException("Native dispatch is unavailable until managed payload protection and durable migration are ready");
    }
}
