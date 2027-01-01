package com.app.api.service.auth;

import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

/**
 * Legacy generic polling authorization is fail-closed. A caller-supplied URL is
 * not an approved destination for a tenant or platform secret. Anonymous calls
 * do not need authorization.
 */
@Component
public final class CredentialAuthResolver {

    public void applyAuth(String credentialId, String organizationId, HttpHeaders headers) {
        if (credentialId != null && !credentialId.isBlank()) {
            throw new IllegalArgumentException("Credential-backed polling is unavailable.");
        }
    }
}
