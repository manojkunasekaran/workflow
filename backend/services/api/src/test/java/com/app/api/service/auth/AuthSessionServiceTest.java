package com.app.api.service.auth;

import com.app.api.config.AuthProperties;
import com.app.api.exception.WorkflowSourceWriterUnavailableException;
import com.app.api.service.WorkflowSourceWriteGuard;
import com.app.persistence.admission.GuardedOidcSessionWriter;
import com.app.common.entity.AuthSession;
import com.app.common.auth.AuthenticationProtocol;
import com.app.common.auth.SignInMethod;
import com.app.common.entity.UserAccount;
import com.app.persistence.repository.AuthSessionRepository;
import jakarta.servlet.http.Cookie;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthSessionServiceTest {
    private static final String OLD_TOKEN = "A".repeat(43);
    private static final String RAW_TOKEN = "B".repeat(42) + "A";
    private static final String EPOCH = "00000000-0000-0000-0000-000000000001";

    @Mock
    private AuthSessionRepository sessionRepository;

    @Mock
    private OrganizationMembershipService membershipService;

    private AuthProperties authProperties;
    private AuthSessionService service;

    @BeforeEach
    void setUp() {
        authProperties = new AuthProperties();
        authProperties.getOauth().setClientId("synthetic-client");
        authProperties.getOauth().setClientSecret("synthetic-secret");
        service = new AuthSessionService(sessionRepository, authProperties, membershipService,
                mock(WorkflowSourceWriteGuard.class), Optional.empty());
    }

    @Test
    void startSession_storesHashOfTokenNotTheTokenItself() {
        when(sessionRepository.insert(any(AuthSession.class))).thenAnswer(inv -> inv.getArgument(0));
        MockHttpServletResponse response = new MockHttpServletResponse();

        AuthSession session = service.startSession(new MockHttpServletRequest(), response, user(), "org-1");

        String token = cookieValue(response, authProperties.getSessionCookieName());
        assertThat(session.getId()).isEqualTo(AuthTokens.sha256Hex(token));
        assertThat(session.getId()).isNotEqualTo(token).matches("[0-9a-f]{64}");
        assertThat(session.getAuthenticationProtocol()).isEqualTo(AuthenticationProtocol.OIDC_ID_TOKEN_V1);
        assertThat(session.getAuthenticationGrantEpoch()).isEqualTo(EPOCH);
    }

    @Test
    void startSession_setsHttpOnlySecureSameSiteCookie() {
        when(sessionRepository.insert(any(AuthSession.class))).thenAnswer(inv -> inv.getArgument(0));
        MockHttpServletResponse response = new MockHttpServletResponse();

        service.startSession(new MockHttpServletRequest(), response, user(), "org-1");

        String header = response.getHeader(HttpHeaders.SET_COOKIE);
        assertThat(header).contains("HttpOnly").contains("Secure").contains("SameSite=Lax").contains("Path=/");
    }

    @Test
    void startSession_revokesPresentedSessionAndIssuesNewToken() {
        when(sessionRepository.insert(any(AuthSession.class))).thenAnswer(inv -> inv.getArgument(0));
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setCookies(new Cookie(authProperties.getSessionCookieName(), OLD_TOKEN));
        MockHttpServletResponse response = new MockHttpServletResponse();

        AuthSession session = service.startSession(request, response, user(), "org-1");

        verify(sessionRepository).deleteById(AuthTokens.sha256Hex(OLD_TOKEN));
        String newToken = cookieValue(response, authProperties.getSessionCookieName());
        assertThat(newToken).isNotEqualTo(OLD_TOKEN);
        assertThat(session.getId()).isEqualTo(AuthTokens.sha256Hex(newToken));
    }

    @Test
    void findValidSession_looksUpByHashAndRejectsExpiredSession() {
        when(sessionRepository.findById(AuthTokens.sha256Hex(RAW_TOKEN)))
                .thenReturn(Optional.of(session(Instant.now().minusSeconds(1))));

        assertThat(service.findValidSession(RAW_TOKEN)).isEmpty();
    }

    @Test
    void findValidSession_acceptsUnexpiredSession() {
        when(sessionRepository.findById(AuthTokens.sha256Hex(RAW_TOKEN)))
                .thenReturn(Optional.of(session(Instant.now().plusSeconds(600))));

        assertThat(service.findValidSession(RAW_TOKEN)).isPresent();
    }

    @Test
    void revokeSession_deletesByHashOfToken() {
        service.revokeSession(RAW_TOKEN);

        verify(sessionRepository).deleteById(AuthTokens.sha256Hex(RAW_TOKEN));
    }

    @Test
    void malformedRawTokensDoNotLookUpOrRevokeAnySession() {
        for (String invalid : new String[]{null, "old-token", "A".repeat(42) + "B", "A".repeat(1000)}) {
            assertThat(service.findValidSession(invalid)).isEmpty();
            service.revokeSession(invalid);
        }
        verifyNoInteractions(sessionRepository);
    }

    @Test
    void cutoverLogoutRevokesTheExactCookieWithNoLegacyDeleteAndClearsCookie() {
        var guard = mock(WorkflowSourceWriteGuard.class);
        doThrow(new WorkflowSourceWriterUnavailableException()).when(guard).requireLegacyWrites();
        var writer = mock(GuardedOidcSessionWriter.class);
        when(writer.revokeCookieSession(AuthTokens.sha256Hex(RAW_TOKEN)))
                .thenReturn(GuardedOidcSessionWriter.Status.REVOKED);
        var guarded = new AuthSessionService(sessionRepository, authProperties, membershipService, guard, Optional.of(writer));
        var request = new MockHttpServletRequest();
        request.setCookies(new Cookie(authProperties.getSessionCookieName(), RAW_TOKEN));
        var response = new MockHttpServletResponse();

        guarded.logout(request, response);

        verify(writer).revokeCookieSession(AuthTokens.sha256Hex(RAW_TOKEN));
        verifyNoInteractions(sessionRepository);
        assertThat(response.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(response.getHeader(HttpHeaders.SET_COOKIE)).contains("Max-Age=0").doesNotContain(RAW_TOKEN);
    }

    @Test
    void uncertainOrMissingCutoverRevocationClearsLocalCookieButNeverClaimsSuccess() {
        var guard = mock(WorkflowSourceWriteGuard.class);
        doThrow(new WorkflowSourceWriterUnavailableException()).when(guard).requireLegacyWrites();
        var writer = mock(GuardedOidcSessionWriter.class);
        when(writer.revokeCookieSession(AuthTokens.sha256Hex(RAW_TOKEN)))
                .thenReturn(GuardedOidcSessionWriter.Status.RECONCILIATION_REQUIRED);
        var request = new MockHttpServletRequest();
        request.setCookies(new Cookie(authProperties.getSessionCookieName(), RAW_TOKEN));
        for (Optional<GuardedOidcSessionWriter> binding : java.util.List.of(Optional.of(writer),
                Optional.<GuardedOidcSessionWriter>empty())) {
            var response = new MockHttpServletResponse();
            var guarded = new AuthSessionService(sessionRepository, authProperties, membershipService, guard, binding);
            assertThatThrownBy(() -> guarded.logout(request, response))
                    .isInstanceOf(WorkflowSourceWriterUnavailableException.class);
            assertThat(response.getHeader(HttpHeaders.SET_COOKIE)).contains("Max-Age=0").doesNotContain(RAW_TOKEN);
        }
        verifyNoInteractions(sessionRepository);
    }

    @Test
    void switchOrganizationCannotRestoreRevokedSessionOrRefreshCookie() {
        var stale = session(Instant.now().plusSeconds(600));
        stale.setActiveOrganizationId("old-org");
        var user = user();
        user.setId(stale.getUserId());
        when(sessionRepository.switchLiveOrganization(eq(stale.getId()), eq(user.getId()),
                eq("old-org"), any(Instant.class), eq("new-org"), eq(AuthenticationProtocol.OIDC_ID_TOKEN_V1), eq(EPOCH))).thenReturn(0L);
        assertThatThrownBy(() -> service.switchActiveOrganization(stale, user, "new-org", false))
                .isInstanceOf(com.app.common.exception.UnauthorizedException.class);
        verify(sessionRepository, never()).save(any(AuthSession.class));
        assertThat(stale.getActiveOrganizationId()).isEqualTo("old-org");
    }

    @Test
    void switchOrganizationReturnsCurrentStoredSessionAndPreservesOriginalExpiry() {
        var stale = session(Instant.now().plusSeconds(600));
        stale.setActiveOrganizationId("old-org");
        var user = user();
        user.setId(stale.getUserId());
        var persisted = session(stale.getExpiresAt());
        persisted.setUserId(user.getId());
        persisted.setActiveOrganizationId("new-org");
        when(sessionRepository.switchLiveOrganization(eq(stale.getId()), eq(user.getId()),
                eq("old-org"), any(Instant.class), eq("new-org"), eq(AuthenticationProtocol.OIDC_ID_TOKEN_V1), eq(EPOCH))).thenReturn(1L);
        when(sessionRepository.findById(stale.getId())).thenReturn(Optional.of(persisted));
        assertThat(service.switchActiveOrganization(stale, user, "new-org", false)).isSameAs(persisted);
        assertThat(persisted.getExpiresAt()).isEqualTo(stale.getExpiresAt());
        verify(sessionRepository, never()).save(any(AuthSession.class));
    }

    @Test
    void sameOrganizationSwitchRechecksSessionAndRejectsRevokedSnapshot() {
        var stale = session(Instant.now().plusSeconds(600));
        stale.setActiveOrganizationId("same-org");
        var user = user();
        user.setId(stale.getUserId());
        when(sessionRepository.findById(stale.getId())).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.switchActiveOrganization(stale, user, "same-org", false))
                .isInstanceOf(com.app.common.exception.UnauthorizedException.class);
        verify(sessionRepository, never()).switchLiveOrganization(any(), any(), any(), any(), any(), any(), any());
        verify(sessionRepository, never()).save(any(AuthSession.class));
    }

    @Test
    void expiredAndForeignSessionRejectBeforeTenantCheckOrPersistence() {
        var expired = session(Instant.now().minusSeconds(1));
        var user = user();
        user.setId(expired.getUserId());
        assertThatThrownBy(() -> service.switchActiveOrganization(expired, user, "org", false))
                .isInstanceOf(com.app.common.exception.UnauthorizedException.class);
        var foreign = session(Instant.now().plusSeconds(600));
        assertThatThrownBy(() -> service.switchActiveOrganization(foreign, user, "org", false))
                .isInstanceOf(com.app.common.exception.UnauthorizedException.class);
        verifyNoInteractions(sessionRepository, membershipService);
    }

    @Test
    void legacyOrWrongProtocolSessionFailsClosedEvenWhenCookieIsRePresented() {
        var old = session(Instant.now().plusSeconds(60));
        old.setAuthenticationProtocol(null);
        old.setAuthenticationGrantEpoch(null);
        when(sessionRepository.findById(AuthTokens.sha256Hex(RAW_TOKEN))).thenReturn(Optional.of(old));
        assertThat(service.findValidSession(RAW_TOKEN)).isEmpty();
        old.setAuthenticationProtocol(AuthenticationProtocol.DEMO_V1);
        assertThat(service.findValidSession(RAW_TOKEN)).isEmpty();
        old.setAuthenticationProtocol(AuthenticationProtocol.OIDC_ID_TOKEN_V1);
        assertThat(service.findValidSession(RAW_TOKEN)).isEmpty();
        old.setAuthenticationGrantEpoch(EPOCH);
        assertThat(service.findValidSession(RAW_TOKEN)).isPresent();
        authProperties.setMode(com.app.common.auth.AuthMode.DEMO);
        assertThat(service.findValidSession(RAW_TOKEN)).isEmpty();
    }

    @Test
    void oldAccountCannotMintSessionAndDifferentEpochCannotSwitch() {
        var legacy = user();
        legacy.setAuthenticationProtocol(null);
        var response = new MockHttpServletResponse();
        assertThatThrownBy(() -> service.startSession(new MockHttpServletRequest(), response, legacy, "org"))
                .isInstanceOf(com.app.common.exception.UnauthorizedException.class);
        assertThat(response.getHeader(HttpHeaders.SET_COOKIE)).isNull();
        var stale = session(Instant.now().plusSeconds(60));
        stale.setActiveOrganizationId("org");
        var current = user();
        current.setId(stale.getUserId());
        current.setAuthenticationGrantEpoch("00000000-0000-0000-0000-000000000002");
        assertThatThrownBy(() -> service.switchActiveOrganization(stale, current, "other", false))
                .isInstanceOf(com.app.common.exception.UnauthorizedException.class);
        verifyNoInteractions(sessionRepository, membershipService);
    }

    private static UserAccount user() {
        UserAccount user = new UserAccount();
        user.setId(new ObjectId());
        user.setSignInMethod(SignInMethod.OAUTH);
        user.setAuthenticationProtocol(AuthenticationProtocol.OIDC_ID_TOKEN_V1);
        user.setAuthenticationGrantEpoch(EPOCH);
        return user;
    }

    private static AuthSession session(Instant expiresAt) {
        AuthSession session = new AuthSession();
        session.setId("hash");
        session.setUserId(new ObjectId());
        session.setExpiresAt(expiresAt);
        session.setAuthenticationProtocol(AuthenticationProtocol.OIDC_ID_TOKEN_V1);
        session.setAuthenticationGrantEpoch(EPOCH);
        return session;
    }

    private static String cookieValue(MockHttpServletResponse response, String name) {
        return response.getHeaders(HttpHeaders.SET_COOKIE).stream()
                .filter(header -> header.startsWith(name + "="))
                .findFirst()
                .map(header -> header.substring(name.length() + 1,
                        header.contains(";") ? header.indexOf(';') : header.length()))
                .orElseThrow(() -> new AssertionError("Cookie was not set: " + name));
    }
}
