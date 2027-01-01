package com.app.api.service.form;

import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.api.service.auth.AuthSessionService;
import com.app.api.service.auth.UserAuthService;
import com.app.common.auth.OrganizationRole;
import com.app.common.entity.AuthSession;
import com.app.common.entity.OrganizationMembership;
import com.app.common.entity.UserAccount;
import com.app.common.exception.AccessDeniedException;
import com.app.common.exception.UnauthorizedException;
import com.app.persistence.repository.OrganizationMembershipRepository;
import com.app.persistence.repository.OrganizationRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TestFormAccessGuardTest {
    private final AuthSessionService sessions = mock(AuthSessionService.class);
    private final UserAuthService users = mock(UserAuthService.class);
    private final OrganizationMembershipRepository memberships = mock(OrganizationMembershipRepository.class);
    private final OrganizationRepository organizations = mock(OrganizationRepository.class);
    private final HttpServletRequest request = mock(HttpServletRequest.class);
    private final TestFormAccessGuard guard = new TestFormAccessGuard(sessions, users, memberships, organizations, new WorkflowSecurityProperties());
    private final ObjectId userId = new ObjectId();

    @Test
    void noCookieOrRevokedSessionCannotResolveAnyOrganization() {
        assertThrows(UnauthorizedException.class, () -> guard.requireOrganization(null, false));
        when(sessions.readSessionTokenFromCookie(request)).thenReturn(Optional.empty());
        assertThrows(UnauthorizedException.class, () -> guard.requireOrganization(request, false));
        when(sessions.readSessionTokenFromCookie(request)).thenReturn(Optional.of("synthetic"));
        when(sessions.requireValidSession("synthetic")).thenThrow(new UnauthorizedException("expired"));
        assertThrows(UnauthorizedException.class, () -> guard.requireOrganization(request, false));
        verifyNoInteractions(users, memberships, organizations);
    }

    @Test
    void authenticatedPlatformAdminStillNeedsExactCurrentOrganizationMembership() {
        authenticated(true);
        when(memberships.findByUserIdAndOrganizationId(userId, "org-1")).thenReturn(Optional.empty());
        assertThrows(AccessDeniedException.class, () -> guard.requireOrganization(request, false));
        OrganizationMembership wrong = member(OrganizationRole.MEMBER);
        wrong.setOrganizationId("org-2");
        when(memberships.findByUserIdAndOrganizationId(userId, "org-1")).thenReturn(Optional.of(wrong));
        assertThrows(AccessDeniedException.class, () -> guard.requireOrganization(request, false));
    }

    @Test
    void memberAndOrganizationAdminAuthorizedButMissingRoleDenied() {
        authenticated(false);
        for (OrganizationRole role : OrganizationRole.values()) {
            when(memberships.findByUserIdAndOrganizationId(userId, "org-1")).thenReturn(Optional.of(member(role)));
            assertEquals("org-1", guard.requireOrganization(request, false));
        }
        when(memberships.findByUserIdAndOrganizationId(userId, "org-1")).thenReturn(Optional.of(member(null)));
        assertThrows(AccessDeniedException.class, () -> guard.requireOrganization(request, false));
    }

    @Test
    void deletedOrganizationOrInvalidAccountRejected() {
        authenticated(false);
        when(organizations.existsById("org-1")).thenReturn(false);
        assertThrows(AccessDeniedException.class, () -> guard.requireOrganization(request, false));
        when(users.requireUser(org.mockito.ArgumentMatchers.any(AuthSession.class))).thenThrow(new UnauthorizedException("account invalid"));
        assertThrows(UnauthorizedException.class, () -> guard.requireOrganization(request, false));
        verifyNoInteractions(memberships);
    }

    @Test
    void cookieAuthenticatedSubmissionRejectsForeignMissingAndOpaqueOriginBeforeSessionLookup() {
        when(sessions.readSessionTokenFromCookie(request)).thenReturn(Optional.of("synthetic"));
        when(request.getHeader("Host")).thenReturn("app.example");
        when(request.getHeader("X-Forwarded-Proto")).thenReturn("https");
        when(request.getHeader("Origin")).thenReturn("https://evil.example", null, "null");
        for (int i = 0; i < 3; i++) {
            assertThrows(AccessDeniedException.class, () -> guard.requireOrganization(request, true));
        }
        verify(sessions, never()).requireValidSession(anyString());
        verifyNoInteractions(users, memberships, organizations);
    }

    @Test
    void sameOriginAndExplicitlyConfiguredOriginPermitCookieSubmissionEvenWithEdgeToggleOff() {
        authenticated(false);
        when(memberships.findByUserIdAndOrganizationId(userId, "org-1")).thenReturn(Optional.of(member(OrganizationRole.MEMBER)));
        when(request.getHeader("Host")).thenReturn("app.example");
        when(request.getHeader("X-Forwarded-Proto")).thenReturn("https");
        when(request.getHeader("Origin")).thenReturn("https://app.example");
        WorkflowSecurityProperties config = new WorkflowSecurityProperties();
        config.setEnabled(false);
        config.setAllowedOrigins(List.of("https://partner.example"));
        TestFormAccessGuard direct = new TestFormAccessGuard(sessions, users, memberships, organizations, config);
        assertEquals("org-1", direct.requireOrganization(request, true));
        when(request.getHeader("Origin")).thenReturn("https://partner.example");
        assertEquals("org-1", direct.requireOrganization(request, true));
        when(request.getHeader("Origin")).thenReturn("https://evil.example");
        assertThrows(AccessDeniedException.class, () -> direct.requireOrganization(request, true));
    }

    private void authenticated(boolean platformAdmin) {
        AuthSession session = new AuthSession();
        session.setUserId(userId);
        session.setActiveOrganizationId("org-1");
        UserAccount user = mock(UserAccount.class);
        when(user.getId()).thenReturn(userId);
        when(user.isPlatformAdmin()).thenReturn(platformAdmin);
        when(sessions.readSessionTokenFromCookie(request)).thenReturn(Optional.of("synthetic"));
        when(sessions.requireValidSession("synthetic")).thenReturn(session);
        when(users.requireUser(org.mockito.ArgumentMatchers.any(AuthSession.class))).thenReturn(user);
        when(organizations.existsById("org-1")).thenReturn(true);
    }

    private OrganizationMembership member(OrganizationRole role) {
        OrganizationMembership membership = new OrganizationMembership();
        membership.setUserId(userId);
        membership.setOrganizationId("org-1");
        membership.setRole(role);
        return membership;
    }
}
