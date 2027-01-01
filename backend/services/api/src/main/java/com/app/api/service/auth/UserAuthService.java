package com.app.api.service.auth;

import com.app.api.config.AuthProperties;
import com.app.api.exception.WorkflowSourceWriterUnavailableException;
import com.app.persistence.admission.GuardedOidcSessionWriter;
import com.app.api.service.WorkflowSourceWriteGuard;
import com.app.persistence.repository.AuthSessionRepository;
import org.springframework.dao.DuplicateKeyException;
import com.app.api.dto.AuthMeResponse;
import com.app.api.dto.AuthOrganizationSummary;
import com.app.common.auth.OrganizationRole;
import com.app.common.auth.SignInMethod;
import com.app.common.auth.AuthenticationProtocol;
import com.app.common.entity.AuthSession;
import com.app.common.entity.Organization;
import com.app.common.entity.UserAccount;
import com.app.common.exception.UnauthorizedException;
import com.app.persistence.repository.OrganizationRepository;
import com.app.persistence.repository.UserAccountRepository;
import lombok.RequiredArgsConstructor;
import org.bson.types.ObjectId;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class UserAuthService {

    private final UserAccountRepository userAccountRepository;
    private final OrganizationRepository organizationRepository;
    private final OrganizationMembershipService membershipService;
    private final AuthProperties authProperties;
    private final WorkflowSourceWriteGuard sourceWriteGuard;
    private final AuthSessionRepository authSessionRepository;
    private final Optional<GuardedOidcSessionWriter> guardedRestrictions;

    /** All session-backed entrypoints must bind the same current account grant. */
    public UserAccount requireUser(AuthSession session) {
        if (session == null || session.getUserId() == null || session.getAuthenticationProtocol() == null)
            throw new UnauthorizedException("Sign in required.");
        UserAccount user = requireUser(session.getUserId());
        if (session.getAuthenticationProtocol() != user.getAuthenticationProtocol()
                || !Objects.equals(session.getAuthenticationGrantEpoch(), user.getAuthenticationGrantEpoch()))
            throw new UnauthorizedException("Sign in required.");
        return user;
    }

    // Account-only lookup is internal, never session authority by itself.
    UserAccount requireUser(ObjectId userId) {
        UserAccount user = userAccountRepository
                .findById(userId)
                .orElseThrow(() -> new UnauthorizedException("User not found."));
        // Session expiry alone is not authentication provenance. DEMO sessions may remain
        // in storage when the deployment switches to OAUTH; never authenticate those
        // accounts (including the platform-admin demo account) in production sign-in mode.
        // Missing or unrecognized provenance also fails closed outside DEMO mode.
        if (!(authProperties.isOauthSignInAvailable() && user.getSignInMethod() == SignInMethod.OAUTH
                    && user.getAuthenticationProtocol() == AuthenticationProtocol.OIDC_ID_TOKEN_V1
                    && AuthenticationProtocol.validOidcGrantEpoch(user.getAuthenticationGrantEpoch()))
                && !(authProperties.isDemoSignInAvailable() && user.getSignInMethod() == SignInMethod.DEMO
                    && user.getAuthenticationProtocol() == AuthenticationProtocol.DEMO_V1
                    && user.getAuthenticationGrantEpoch() == null)) {
            throw new UnauthorizedException("Sign in required.");
        }
        if (user.getSignInMethod() == SignInMethod.OAUTH) {
            // The persisted flag is only a sign-in grant, never current authority.
            // A changed policy can remove privilege from every existing session.
            if (user.isPlatformAdmin() && !hasConfiguredAuthority(user)) {
                revokeObservedOperatorGrant(user);
                // A policy-rejected grant never continues, even if revocation
                // persistence was unavailable or its commit outcome was unknown.
                throw new UnauthorizedException("Sign in required.");
            }
        }
        return user;
    }

    private void revokeObservedOperatorGrant(UserAccount user) {
        try {
            sourceWriteGuard.requireLegacyWrites();
        } catch (WorkflowSourceWriterUnavailableException coordinatedMode) {
            guardedRestrictions.ifPresent(writer -> writer.revokeObservedOperatorGrant(user.getId(),
                    user.getAuthenticationGrantEpoch(), user.getProviderUserId(), user.getEmail(),
                    user.getOauthEmailVerified()));
            return; // No uncoordinated write when the guarded writer is absent or failed.
        }
        authSessionRepository.deleteByUserId(user.getId());
    }

    private boolean hasConfiguredAuthority(UserAccount user) {
        return user.getSignInMethod() == SignInMethod.OAUTH
                && user.getAuthenticationProtocol() == AuthenticationProtocol.OIDC_ID_TOKEN_V1
                && authProperties.isConfiguredPlatformAdmin(user.getProviderUserId(), user.getEmail(),
                        Boolean.TRUE.equals(user.getOauthEmailVerified()));
    }

    public AuthMeResponse buildMeResponse(UserAccount user, AuthSession session) {
        List<AuthOrganizationSummary> organizations =
                membershipService.listOrganizationsForUser(user, user.isPlatformAdmin());
        return AuthMeResponse.builder()
                .userId(user.getId().toHexString())
                .email(user.getEmail())
                .displayName(user.getDisplayName())
                .pictureUrl(user.getPictureUrl())
                .platformAdmin(user.isPlatformAdmin())
                .signInRequired(authProperties.isSignInRequired())
                .authMode(authProperties.getMode())
                .activeOrganizationId(session != null && organizations.stream()
                        .anyMatch(org -> org.getId().equals(session.getActiveOrganizationId()))
                        ? session.getActiveOrganizationId() : null)
                .organizations(organizations)
                .build();
    }

    /** The provider exchange is the only public entry point for OAuth identity updates. */
    public UserAccount upsertOAuthUser(OAuthSignInService.VerifiedOAuthIdentity identity) {
        if (!authProperties.isOauthSignInAvailable() || identity == null) {
            throw new UnauthorizedException("Sign in required.");
        }
        return upsertOAuthUser(identity.subject(), identity.email(), identity.emailVerified(),
                identity.displayName(), identity.pictureUrl());
    }

    // Private persistence operation: only the typed signed provider result can
    // stamp this protocol. Tests exercise actual synthetic signed exchanges.
    private UserAccount upsertOAuthUser(
            String providerUserId, String email, boolean emailVerified, String displayName, String pictureUrl) {
        if (!authProperties.isOauthSignInAvailable() || providerUserId == null || providerUserId.isBlank()) {
            throw new UnauthorizedException("Sign in required.");
        }
        sourceWriteGuard.requireLegacyWrites();
        var existing = userAccountRepository.findBySignInMethodAndProviderUserId(SignInMethod.OAUTH, providerUserId);
        UserAccount user = existing.orElseGet(() -> {
                    UserAccount created = new UserAccount();
                    created.setId(new ObjectId());
                    created.setSignInMethod(SignInMethod.OAUTH);
                    created.setProviderUserId(providerUserId);
                    return created;
                });
        boolean previousPrivilege = user.isPlatformAdmin();
        boolean renewGrant = user.getAuthenticationProtocol() != AuthenticationProtocol.OIDC_ID_TOKEN_V1
                || !AuthenticationProtocol.validOidcGrantEpoch(user.getAuthenticationGrantEpoch())
                || !Objects.equals(user.getEmail(), email)
                || !Objects.equals(user.getOauthEmailVerified(), emailVerified);
        user.setAuthenticationProtocol(AuthenticationProtocol.OIDC_ID_TOKEN_V1);
        user.setEmail(email);
        user.setOauthEmailVerified(emailVerified);
        user.setDisplayName(displayName);
        user.setPictureUrl(pictureUrl);
        user.setPlatformAdmin(hasConfiguredAuthority(user));
        renewGrant = renewGrant || previousPrivilege != user.isPlatformAdmin();
        if (renewGrant) user.setAuthenticationGrantEpoch(UUID.randomUUID().toString());

        UserAccount saved;
        try {
            saved = userAccountRepository.save(user);
        } catch (DuplicateKeyException concurrentSignIn) {
            // The required unique provider identity index rejects a duplicate
            // concurrent first login. Retry through a fresh provider exchange.
            throw new UnauthorizedException("Sign-in could not be completed. Please try again.");
        }
        if (previousPrivilege != saved.isPlatformAdmin() || (renewGrant && existing.isPresent())) {
            // Existing sessions also fail independently on protocol/epoch mismatch
            // before cleanup. No ordinary unchanged-authority login revokes peers.
            authSessionRepository.deleteByUserId(saved.getId());
        }
        ensureDefaultOrganization(saved);
        return saved;
    }

    public String initialOAuthOrganizationId(UserAccount user) {
        if (user.getSignInMethod() != SignInMethod.OAUTH
                || user.getAuthenticationProtocol() != AuthenticationProtocol.OIDC_ID_TOKEN_V1
                || !AuthenticationProtocol.validOidcGrantEpoch(user.getAuthenticationGrantEpoch())) {
            throw new UnauthorizedException("Sign in required.");
        }
        if (user.isPlatformAdmin() && hasConfiguredAuthority(user)) {
            return DemoSignInService.DEFAULT_ORG_ID;
        }
        return membershipService.listOrganizationsForUser(user, false).stream()
                .map(AuthOrganizationSummary::getId).findFirst()
                .orElseThrow(() -> new UnauthorizedException("No organization available for this user."));
    }

    public void ensureDefaultOrganizationForUser(UserAccount user) {
        sourceWriteGuard.requireLegacyWrites();
        ensureDefaultOrganization(user);
    }

    private void ensureDefaultOrganization(UserAccount user) {
        if (user.getSignInMethod() != SignInMethod.OAUTH
                || user.getAuthenticationProtocol() != AuthenticationProtocol.OIDC_ID_TOKEN_V1
                || !AuthenticationProtocol.validOidcGrantEpoch(user.getAuthenticationGrantEpoch())) {
            return; // Legacy OAuth accounts must sign in; DEMO provisioning is separate.
        }
        if (user.isPlatformAdmin()) {
            // Global operators can select the reserved operator org without
            // durable membership; demotion cannot leave a fallback org grant.
            return;
        }
        if (!membershipService.listOrganizationsForUser(user, false).isEmpty()) {
            return;
        }
        // The existing organization _id supports named IDs (platform-admin-org).
        // Account-specific namespace makes retries use the same tenant.
        String organizationId = "personal-" + user.getId().toHexString();
        if (!organizationRepository.existsById(organizationId)) {
            Organization org = new Organization();
            org.setId(organizationId);
            String label = user.getDisplayName();
            if (label == null || label.isBlank()) {
                label = "My";
            }
            org.setName(label.trim() + " Organization");
            org.setSettings(new HashMap<>());
            try {
                organizationRepository.insert(org);
            } catch (DuplicateKeyException concurrentProvision) {
                // Same deterministic account-owned ID can only be created by
                // another retry of this verified account or explicit admin.
                // Never overwrite an already created organization.
                throw new UnauthorizedException("Sign-in could not be completed. Please try again.");
            }
        }
        try {
            membershipService.addMembership(user.getId(), organizationId, OrganizationRole.ORGANIZATION_ADMIN);
        } catch (DuplicateKeyException concurrentProvision) {
            throw new UnauthorizedException("Sign-in could not be completed. Please try again.");
        }
    }
}
