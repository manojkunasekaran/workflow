package com.app.api.service.form;

import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.api.policy.edge.OriginCheckFilter.TrustedOrigins;
import com.app.api.service.auth.AuthSessionService;
import com.app.api.service.auth.UserAuthService;
import com.app.common.auth.OrganizationRole;
import com.app.common.entity.AuthSession;
import com.app.common.entity.UserAccount;
import com.app.common.exception.AccessDeniedException;
import com.app.common.exception.UnauthorizedException;
import com.app.persistence.repository.OrganizationMembershipRepository;
import com.app.persistence.repository.OrganizationRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Service;

/**
 * Signed-in TEST form authority. Never trusts a submitted organization ID,
 * a form step token, a public slug, or the platform administrator flag.
 * External share credentials are not yet accepted by this guard.
 */
@Service
public class TestFormAccessGuard {
    private final AuthSessionService sessions;
    private final UserAuthService users;
    private final OrganizationMembershipRepository memberships;
    private final OrganizationRepository organizations;
    private final TrustedOrigins trustedOrigins;

    public TestFormAccessGuard(AuthSessionService sessions, UserAuthService users,
                               OrganizationMembershipRepository memberships,
                               OrganizationRepository organizations, WorkflowSecurityProperties security) {
        this.sessions = sessions;
        this.users = users;
        this.memberships = memberships;
        this.organizations = organizations;
        this.trustedOrigins = new TrustedOrigins(security.getAllowedOrigins());
    }

    String requireOrganization(HttpServletRequest request, boolean submission) {
        if (request == null) {
            throw new UnauthorizedException("Sign in required.");
        }
        String token = sessions.readSessionTokenFromCookie(request)
                .orElseThrow(() -> new UnauthorizedException("Sign in required."));
        // Unlike anonymous PROD forms, a TEST submission uses ambient cookie authority.
        // Check here, not just in the raw-URI edge filter, so path aliases cannot bypass it.
        // Deliberately required even if the optional edge filter is disabled.
        if (submission && !trustedOrigins.allows(request)) {
            throw new AccessDeniedException("Form unavailable.");
        }
        AuthSession session = sessions.requireValidSession(token);
        if (session.getUserId() == null) {
            throw new UnauthorizedException("Sign in required.");
        }
        UserAccount user = users.requireUser(session.getUserId());
        if (!session.getUserId().equals(user.getId())) {
            throw new UnauthorizedException("Sign in required.");
        }
        String organization = session.getActiveOrganizationId();
        if (organization == null || organization.isBlank() || !organizations.existsById(organization)) {
            throw new AccessDeniedException("Form unavailable.");
        }
        boolean member = memberships.findByUserIdAndOrganizationId(user.getId(), organization)
                .filter(membership -> user.getId().equals(membership.getUserId()))
                .filter(membership -> organization.equals(membership.getOrganizationId()))
                .map(membership -> membership.getRole() == OrganizationRole.MEMBER
                        || membership.getRole() == OrganizationRole.ORGANIZATION_ADMIN)
                .orElse(false);
        if (!member) {
            throw new AccessDeniedException("Form unavailable.");
        }
        return organization;
    }
}
