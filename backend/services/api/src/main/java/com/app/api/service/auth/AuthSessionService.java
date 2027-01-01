package com.app.api.service.auth;

import com.app.api.config.AuthProperties;
import com.app.api.exception.WorkflowSourceWriterUnavailableException;
import com.app.persistence.admission.GuardedOidcSessionWriter;
import com.app.api.service.WorkflowSourceWriteGuard;
import com.app.common.entity.AuthSession;
import com.app.common.auth.AuthenticationProtocol;
import com.app.common.auth.SignInMethod;
import com.app.common.entity.UserAccount;
import com.app.common.exception.UnauthorizedException;
import com.app.persistence.repository.AuthSessionRepository;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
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
    private final Optional<GuardedOidcSessionWriter> guardedRestrictions;

    /**
     * Starts a session after a successful sign-in. A session already presented by this browser is revoked
     * and a fresh token is issued, so a pre-sign-in session identifier never becomes valid (session fixation).
     */
    public AuthSession startSession(
            HttpServletRequest request, HttpServletResponse response, UserAccount user, String activeOrganizationId) {
        sourceWriteGuard.requireLegacyWrites();
        AuthenticationProtocol protocol = expectedProtocol();
        if (!matchesAccount(user, protocol)) throw invalidSession();
        readSessionTokenFromCookie(request).filter(AuthTokens::isCanonicalToken)
                .ifPresent(token -> sessionRepository.deleteById(AuthTokens.sha256Hex(token)));

        String token = AuthTokens.newToken();
        AuthSession session = new AuthSession();
        session.setId(AuthTokens.sha256Hex(token));
        session.setUserId(user.getId());
        session.setActiveOrganizationId(activeOrganizationId);
        session.setAuthenticationProtocol(protocol);
        session.setAuthenticationGrantEpoch(user.getAuthenticationGrantEpoch());
        session.setExpiresAt(Instant.now().plus(authProperties.getSessionTtl()));
        AuthSession saved = sessionRepository.insert(session);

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

    /** Clears the browser cookie even if the server cannot verify revocation. */
    public void logout(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        try {
            readSessionTokenFromCookie(request).ifPresent(this::revokeSession);
        } finally {
            clearSessionCookie(response);
        }
    }

    /** Deletes only the session identified by the presented cookie. */
    void revokeSession(String token) {
        if (!AuthTokens.isCanonicalToken(token)) return;
        String digest = AuthTokens.sha256Hex(token);
        try {
            sourceWriteGuard.requireLegacyWrites();
        } catch (WorkflowSourceWriterUnavailableException coordinatedMode) {
            var writer = guardedRestrictions.orElseThrow(WorkflowSourceWriterUnavailableException::new);
            var status = writer.revokeCookieSession(digest);
            if (status != GuardedOidcSessionWriter.Status.REVOKED
                    && status != GuardedOidcSessionWriter.Status.ALREADY_INACTIVE) {
                // An unavailable or uncertain transaction is not server-side logout.
                throw new WorkflowSourceWriterUnavailableException();
            }
            return;
        }
        sessionRepository.deleteById(digest);
    }

    public AuthSession switchActiveOrganization(
            AuthSession session, UserAccount user, String organizationId, boolean platformAdmin) {
        sourceWriteGuard.requireLegacyWrites();
        if (session == null || user == null || session.getId() == null || user.getId() == null
                || !user.getId().equals(session.getUserId()) || !isActive(session)
                || platformAdmin != user.isPlatformAdmin()
                || !matchesAccount(user, session.getAuthenticationProtocol())
                || !java.util.Objects.equals(user.getAuthenticationGrantEpoch(), session.getAuthenticationGrantEpoch())) {
            throw invalidSession();
        }
        membershipService.assertCanAccessOrganization(user.getId(), organizationId, platformAdmin);
        // A previous read is not permission to recreate a revoked session. The
        // update is non-upserting and checks the exact session owner, previous
        // tenant and expiry at the write boundary. A no-op switch still rechecks
        // the current persisted session instead of trusting the old snapshot.
        if (!java.util.Objects.equals(session.getActiveOrganizationId(), organizationId)
                && sessionRepository.switchLiveOrganization(session.getId(), user.getId(),
                        session.getActiveOrganizationId(), Instant.now(), organizationId,
                        session.getAuthenticationProtocol(), session.getAuthenticationGrantEpoch()) != 1L) {
            throw invalidSession();
        }
        return sessionRepository.findById(session.getId())
                .filter(current -> user.getId().equals(current.getUserId()) && isActive(current)
                        && java.util.Objects.equals(organizationId, current.getActiveOrganizationId())
                        && java.util.Objects.equals(user.getAuthenticationGrantEpoch(), current.getAuthenticationGrantEpoch())
                        && user.getAuthenticationProtocol() == current.getAuthenticationProtocol())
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

    private AuthenticationProtocol expectedProtocol() {
        if (authProperties.isOauthSignInAvailable()) return AuthenticationProtocol.OIDC_ID_TOKEN_V1;
        if (authProperties.isDemoSignInAvailable()) return AuthenticationProtocol.DEMO_V1;
        return null;
    }

    private static boolean matchesAccount(UserAccount user, AuthenticationProtocol protocol) {
        if (protocol == null || user == null || user.getId() == null
                || user.getAuthenticationProtocol() != protocol) return false;
        return protocol == AuthenticationProtocol.OIDC_ID_TOKEN_V1
                ? user.getSignInMethod() == SignInMethod.OAUTH
                    && AuthenticationProtocol.validOidcGrantEpoch(user.getAuthenticationGrantEpoch())
                : protocol == AuthenticationProtocol.DEMO_V1 && user.getSignInMethod() == SignInMethod.DEMO
                    && user.getAuthenticationGrantEpoch() == null;
    }

    private boolean isActive(AuthSession session) {
        AuthenticationProtocol protocol = expectedProtocol();
        return protocol != null && session.getAuthenticationProtocol() == protocol
                && (protocol == AuthenticationProtocol.OIDC_ID_TOKEN_V1
                    ? AuthenticationProtocol.validOidcGrantEpoch(session.getAuthenticationGrantEpoch())
                    : session.getAuthenticationGrantEpoch() == null)
                && session.getExpiresAt() != null && session.getExpiresAt().isAfter(Instant.now());
    }
}
