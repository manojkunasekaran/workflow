package com.app.api.service.auth;

import com.app.api.context.AuthContext;
import com.app.common.entity.CredentialScope;
import com.app.common.entity.IntegrationCredential;
import com.app.persistence.repository.IntegrationCredentialRepository;
import lombok.RequiredArgsConstructor;
import org.bson.types.ObjectId;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * The single rule for loading a credential by id in the API.
 *
 * <p>A credential is usable by an organization only when it is:
 * <ul>
 *   <li>an ORG_SHARED or PERSONAL credential owned by that organization (PERSONAL additionally requires the
 *       authenticated caller to be its owner; background work has no caller and cannot use PERSONAL credentials), or</li>
 *   <li>an admin-managed PLATFORM credential, which is a shared fallback for every organization.</li>
 * </ul>
 * Anything else, including another organization's credential id, resolves to empty so that callers can
 * answer "not found" without revealing that the id exists.
 */
@Component
@RequiredArgsConstructor
public class CredentialLookup {

    private final IntegrationCredentialRepository repository;

    public Optional<IntegrationCredential> findUsable(String credentialId, String organizationId) {
        if (credentialId == null || credentialId.isBlank()) {
            return Optional.empty();
        }

        if (organizationId != null && !organizationId.isBlank()) {
            Optional<IntegrationCredential> owned = repository.findByIdAndOrganizationId(credentialId, organizationId)
                    .filter(c -> c.getCredentialScope() == CredentialScope.ORG_SHARED || isCallerOwner(c));
            if (owned.isPresent()) {
                return owned;
            }
        }

        return repository.findById(credentialId)
                .filter(credential -> credential.getCredentialScope() == CredentialScope.PLATFORM);
    }

    /**
     * True when the authenticated caller owns the credential. Background work has no caller and owns nothing.
     * Only ORG_SHARED and PLATFORM credentials are shared; every other scope (including a missing scope) needs an owner match.
     */
    public static boolean isCallerOwner(IntegrationCredential credential) {
        ObjectId caller = AuthContext.currentUserIdOrNull();
        return caller != null && caller.toHexString().equals(credential.getUserId());
    }
}
