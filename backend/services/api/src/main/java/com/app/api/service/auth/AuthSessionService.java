package com.app.api.service.auth;

import com.app.api.config.AuthProperties;
import com.app.api.service.WorkflowSourceWriteGuard;
import com.app.common.entity.AuthSession;
import com.app.common.entity.UserAccount;
import com.app.common.exception.UnauthorizedException;
import com.app.persistence.repository.AuthSessionRepository;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.bson.types.ObjectId;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Optional;

/**
 * Server-side sessions. The browser holds a random token in an HttpOnly cookie; the database stores only
 * the SHA-256 of that token as the document {@code _id}, so a leaked collection cannot be replayed.
 */
@Service
@RequiredArgsConstructor
public class AuthSessionService {

    private final AuthSessionRepository sessionRepository;
    private final AuthProperties authProperties;
    private final OrganizationMembershipService membershipService;
    private final WorkflowSourceWriteGuard sourceWriteGuard;

    /**
     * Starts a session after a successful sign-in. A session already presented by this browser is revoked
     * and a fresh token is issued, so a pre-sign-in session identifier never becomes valid (session fixation).
     */
    public AuthSession startSession(
            HttpServletRequest request, HttpServletResponse response, UserAccount user, String activeOrganizationId) {
        sourceWriteGuard.requireLegacyWrites();
        readSessionTokenFromCookie(request).ifPresent(this::revokeSession);

        String token = AuthTokens.newToken();
        AuthSession session = new AuthSession();
        session.setId(AuthTokens.sha256Hex(token));
        session.setUserId(user.getId());
        session.setActiveOrganizationId(activeOrganizationId);
        session.setExpiresAt(Instant.now().plus(authProperties.getSessionTtl()));
        AuthSession saved = sessionRepository.save(session);

        writeSessionCookie(response, token);
        return saved;
    }

    public Optional<AuthSession> findValidSession(String token) {
        if (!AuthTokens.isCanonicalToken(token)) {
            return Optional.empty();
        }
        return sessionRepository.findById(AuthTokens.sha256Hex(token)).filter(this::isActive);
    }

    public AuthSession requireValidSession(String token) {
        return findValidSession(token)
                .orElseThrow(() -> new UnauthorizedException("Session is invalid or expired."));
    }

    /** Deletes the session identified by the raw cookie token (sign-out). */
    public void revokeSession(String token) {
        if (AuthTokens.isCanonicalToken(token)) {
            sessionRepository.deleteById(AuthTokens.sha256Hex(token));
        }
    }

    /**
     * Revokes every session of a user ("sign out everywhere"). Call this on password change, role change
     * or any other privilege change.
     *
     * @return number of sessions deleted
     */
    public long revokeAllSessionsForUser(ObjectId userId) {
        return sessionRepository.deleteByUserId(userId);
    }

    public AuthSession switchActiveOrganization(
            AuthSession session, UserAccount user, String organizationId, boolean platformAdmin) {
        sourceWriteGuard.requireLegacyWrites();
        if (session == null || user == null || session.getId() == null || user.getId() == null
                || !user.getId().equals(session.getUserId()) || !isActive(session)) {
            throw invalidSession();
        }
        membershipService.assertCanAccessOrganization(user.getId(), organizationId, platformAdmin);
        // A previous read is not permission to recreate a revoked session. The
        // update is non-upserting and checks the exact session owner, previous
        // tenant and expiry at the write boundary. A no-op switch still rechecks
        // the current persisted session instead of trusting the old snapshot.
        if (!java.util.Objects.equals(session.getActiveOrganizationId(), organizationId)
                && sessionRepository.switchLiveOrganization(session.getId(), user.getId(),
                        session.getActiveOrganizationId(), Instant.now(), organizationId) != 1L) {
            throw invalidSession();
        }
        return sessionRepository.findById(session.getId())
                .filter(current -> user.getId().equals(current.getUserId()) && isActive(current)
                        && java.util.Objects.equals(organizationId, current.getActiveOrganizationId()))
                .orElseThrow(AuthSessionService::invalidSession);
    }

    /** Writes the session cookie. The value is the raw token, never the stored hash. */
    public void writeSessionCookie(HttpServletResponse response, String token) {
        AuthCookies.write(response, authProperties, authProperties.getSessionCookieName(), token,
                authProperties.getSessionTtl());
    }

    public void clearSessionCookie(HttpServletResponse response) {
        AuthCookies.clear(response, authProperties, authProperties.getSessionCookieName());
    }

    /** Returns the raw session token from the cookie, if present. */
    public Optional<String> readSessionTokenFromCookie(HttpServletRequest request) {
        return AuthCookies.read(request, authProperties.getSessionCookieName());
    }

    private static UnauthorizedException invalidSession() {
        return new UnauthorizedException("Session changed, expired or was revoked. Sign in again.");
    }

    private boolean isActive(AuthSession session) {
        return session.getExpiresAt() != null && session.getExpiresAt().isAfter(Instant.now());
    }
}
