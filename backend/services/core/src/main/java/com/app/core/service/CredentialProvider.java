package com.app.core.service;

import com.app.common.entity.CredentialScope;
import com.app.common.entity.IntegrationCredential;
import com.app.crypto.util.EncryptionService;
import com.app.persistence.repository.IntegrationCredentialRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor
public class CredentialProvider {

    private final IntegrationCredentialRepository repository;
    private final EncryptionService encryptionService;

    /**
     * Resolves and decrypts a credential. It first tries to find an explicitly passed credential ID.
     * If found, it validates that it belongs to the current org (unless PLATFORM scoped).
     * If no credential ID is provided, it tries to find a fallback (ORG_SHARED then PLATFORM).
     */
    public Optional<Map<String, String>> resolveCredentials(String credentialId, String connectorId, com.app.core.model.ExecutionContext context) {
        return resolveCredential(credentialId, connectorId, context).map(IntegrationCredential::getCredentials);
    }

    public Optional<IntegrationCredential> resolveCredential(String credentialId, String connectorId, com.app.core.model.ExecutionContext context) {
        String orgId = context != null ? context.getOrganizationId() : null;
        String userId = context != null ? context.getUserId() : null;

        IntegrationCredential credential = null;

        // 1. If explicit ID provided, fetch and validate access (fail closed)
        if (credentialId != null && !credentialId.isBlank()) {
            credential = repository.findById(credentialId).orElse(null);
            if (credential != null && !isAccessible(credential, orgId, userId)) {
                log.warn("Denied use of credential {} (scope={}) for organization {}",
                        credentialId, credential.getCredentialScope(), orgId);
                return Optional.empty();
            }
        }

        // 2. Fallback logic if explicit credential not provided or not found
        if (credential == null && connectorId != null) {
            // Try ORG_SHARED first if tenant organization context is present
            if (orgId != null && !orgId.isBlank()) {
                credential = repository.findByOrganizationIdAndConnectorId(orgId, connectorId).stream()
                    .filter(c -> c.getCredentialScope() == com.app.common.entity.CredentialScope.ORG_SHARED)
                    .findFirst().orElse(null);
            }
                
            // Then try PLATFORM
            if (credential == null) {
                credential = repository.findByCredentialScope(com.app.common.entity.CredentialScope.PLATFORM).stream()
                    .filter(c -> connectorId.equals(c.getConnectorId()))
                    .findFirst().orElse(null);
            }
        }

        // 3. Decrypt and return
        if (credential != null) {
            if (credential.getCredentials() != null) {
                credential.setCredentials(encryptionService.decryptMap(credential.getCredentials()));
            }
            return Optional.of(credential);
        }

        return Optional.empty();
    }

    /**
     * Access rules for an explicitly referenced credential. Fails closed: a credential that does not match
     * one of the rules below, including one with a missing scope or owner, is denied.
     * <ul>
     *   <li>PLATFORM: admin-managed shared fallback, usable by any organization (creation is restricted to platform admins).</li>
     *   <li>ORG_SHARED: the caller's organization must own it.</li>
     *   <li>PERSONAL: the caller's organization and user must own it.</li>
     * </ul>
     */
    private static boolean isAccessible(IntegrationCredential credential, String orgId, String userId) {
        CredentialScope scope = credential.getCredentialScope();
        if (scope == CredentialScope.PLATFORM) {
            return true;
        }
        if (orgId == null || orgId.isBlank() || !orgId.equals(credential.getOrganizationId())) {
            return false;
        }
        if (scope == CredentialScope.ORG_SHARED) {
            return true;
        }
        if (scope == CredentialScope.PERSONAL) {
            return userId != null && !userId.isBlank() && userId.equals(credential.getUserId());
        }
        return false;
    }
}
