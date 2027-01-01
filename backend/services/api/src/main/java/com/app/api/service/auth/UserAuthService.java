package com.app.api.service.auth;

import com.app.api.config.AuthProperties;
import com.app.api.service.WorkflowSourceWriteGuard;
import com.app.persistence.repository.AuthSessionRepository;
import org.springframework.dao.DuplicateKeyException;
import com.app.api.dto.AuthMeResponse;
import com.app.api.dto.AuthOrganizationSummary;
import com.app.common.auth.OrganizationRole;
import com.app.common.auth.SignInMethod;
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

@Service
@RequiredArgsConstructor
public class UserAuthService {

    private final UserAccountRepository userAccountRepository;
    private final OrganizationRepository organizationRepository;
    private final OrganizationMembershipService membershipService;
    private final AuthProperties authProperties;
    private final WorkflowSourceWriteGuard sourceWriteGuard;
    private final AuthSessionRepository authSessionRepository;

    public UserAccount requireUser(ObjectId userId) {
        UserAccount user = userAccountRepository
                .findById(userId)
                .orElseThrow(() -> new UnauthorizedException("User not found."));
        // Session expiry alone is not authentication provenance. DEMO sessions may remain
        // in storage when the deployment switches to OAUTH; never authenticate those
        // accounts (including the platform-admin demo account) in production sign-in mode.
        // Missing or unrecognized provenance also fails closed outside DEMO mode.
        if (!(authProperties.isOauthSignInAvailable() && user.getSignInMethod() == SignInMethod.OAUTH)
                && !(authProperties.isDemoSignInAvailable() && user.getSignInMethod() == SignInMethod.DEMO)) {
            throw new UnauthorizedException("Sign in required.");
        }
        if (user.getSignInMethod() == SignInMethod.OAUTH) {
            // The persisted flag is only a sign-in grant, never current authority.
            // A changed policy can remove privilege from every existing session.
            if (user.isPlatformAdmin() && !hasConfiguredAuthority(user)) {
                // Revocation is always restrictive, including cutover mode. No
                // stale session may survive an observed authority removal.
                authSessionRepository.deleteByUserId(userId);
                // Do not continue the current request using the deleted session.
                // Re-authentication creates a new grant under the current policy.
                throw new UnauthorizedException("Sign in required.");
            }
        }
        return user;
    }

    private boolean hasConfiguredAuthority(UserAccount user) {
        return user.getSignInMethod() == SignInMethod.OAUTH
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

    // Package-internal persistence operation; callers outside auth must present the typed
    // provider-exchange result above rather than supply a request-controlled verification flag.
    UserAccount upsertOAuthUser(
            String providerUserId, String email, boolean emailVerified, String displayName, String pictureUrl) {
        if (!authProperties.isOauthSignInAvailable() || providerUserId == null || providerUserId.isBlank()) {
            throw new UnauthorizedException("Sign in required.");
        }
        sourceWriteGuard.requireLegacyWrites();
        UserAccount user = userAccountRepository
                .findBySignInMethodAndProviderUserId(SignInMethod.OAUTH, providerUserId)
                .orElseGet(() -> {
                    UserAccount created = new UserAccount();
                    created.setId(new ObjectId());
                    created.setSignInMethod(SignInMethod.OAUTH);
                    created.setProviderUserId(providerUserId);
                    return created;
                });
        boolean previousPrivilege = user.isPlatformAdmin();
        user.setEmail(email);
        user.setOauthEmailVerified(emailVerified);
        user.setDisplayName(displayName);
        user.setPictureUrl(pictureUrl);
        user.setPlatformAdmin(hasConfiguredAuthority(user));

        UserAccount saved;
        try {
            saved = userAccountRepository.save(user);
        } catch (DuplicateKeyException concurrentSignIn) {
            // The required unique provider identity index rejects a duplicate
            // concurrent first login. Retry through a fresh provider exchange.
            throw new UnauthorizedException("Sign-in could not be completed. Please try again.");
        }
        if (previousPrivilege != saved.isPlatformAdmin()) {
            // Prevent old sessions from retaining/elevating newly changed authority.
            authSessionRepository.deleteByUserId(saved.getId());
        }
        ensureDefaultOrganization(saved);
        return saved;
    }

    public String initialOAuthOrganizationId(UserAccount user) {
        if (user.getSignInMethod() != SignInMethod.OAUTH) {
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
        if (user.getSignInMethod() != SignInMethod.OAUTH) {
            return; // Explicit demo provisioning belongs to DemoSignInService.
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
