package com.app.api.service.auth;

import com.app.api.config.AuthProperties;
import com.app.common.entity.AuthSession;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthSessionServiceTest {

    @Mock
    private AuthSessionRepository sessionRepository;

    @Mock
    private OrganizationMembershipService membershipService;

    private AuthProperties authProperties;
    private AuthSessionService service;

    @BeforeEach
    void setUp() {
        authProperties = new AuthProperties();
        service = new AuthSessionService(sessionRepository, authProperties, membershipService,
                org.mockito.Mockito.mock(com.app.api.service.WorkflowSourceWriteGuard.class));
    }

    @Test
    void startSession_storesHashOfTokenNotTheTokenItself() {
        when(sessionRepository.save(any(AuthSession.class))).thenAnswer(inv -> inv.getArgument(0));
        MockHttpServletResponse response = new MockHttpServletResponse();

        AuthSession session = service.startSession(new MockHttpServletRequest(), response, user(), "org-1");

        String token = cookieValue(response, authProperties.getSessionCookieName());
        assertThat(session.getId()).isEqualTo(AuthTokens.sha256Hex(token));
        assertThat(session.getId()).isNotEqualTo(token).matches("[0-9a-f]{64}");
    }

    @Test
    void startSession_setsHttpOnlySecureSameSiteCookie() {
        when(sessionRepository.save(any(AuthSession.class))).thenAnswer(inv -> inv.getArgument(0));
        MockHttpServletResponse response = new MockHttpServletResponse();

        service.startSession(new MockHttpServletRequest(), response, user(), "org-1");

        String header = response.getHeader(HttpHeaders.SET_COOKIE);
        assertThat(header).contains("HttpOnly").contains("Secure").contains("SameSite=Lax").contains("Path=/");
    }

    @Test
    void startSession_revokesPresentedSessionAndIssuesNewToken() {
        when(sessionRepository.save(any(AuthSession.class))).thenAnswer(inv -> inv.getArgument(0));
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setCookies(new Cookie(authProperties.getSessionCookieName(), "old-token"));
        MockHttpServletResponse response = new MockHttpServletResponse();

        AuthSession session = service.startSession(request, response, user(), "org-1");

        verify(sessionRepository).deleteById(AuthTokens.sha256Hex("old-token"));
        String newToken = cookieValue(response, authProperties.getSessionCookieName());
        assertThat(newToken).isNotEqualTo("old-token");
        assertThat(session.getId()).isEqualTo(AuthTokens.sha256Hex(newToken));
    }

    @Test
    void findValidSession_looksUpByHashAndRejectsExpiredSession() {
        when(sessionRepository.findById(AuthTokens.sha256Hex("raw-token")))
                .thenReturn(Optional.of(session(Instant.now().minusSeconds(1))));

        assertThat(service.findValidSession("raw-token")).isEmpty();
    }

    @Test
    void findValidSession_acceptsUnexpiredSession() {
        when(sessionRepository.findById(AuthTokens.sha256Hex("raw-token")))
                .thenReturn(Optional.of(session(Instant.now().plusSeconds(600))));

        assertThat(service.findValidSession("raw-token")).isPresent();
    }

    @Test
    void revokeSession_deletesByHashOfToken() {
        service.revokeSession("raw-token");

        verify(sessionRepository).deleteById(AuthTokens.sha256Hex("raw-token"));
    }

    @Test
    void revokeAllSessionsForUser_deletesEverySessionOfTheUser() {
        ObjectId userId = new ObjectId();
        when(sessionRepository.deleteByUserId(userId)).thenReturn(3L);

        assertThat(service.revokeAllSessionsForUser(userId)).isEqualTo(3L);
    }

    private static UserAccount user() {
        UserAccount user = new UserAccount();
        user.setId(new ObjectId());
        return user;
    }

    private static AuthSession session(Instant expiresAt) {
        AuthSession session = new AuthSession();
        session.setId("hash");
        session.setUserId(new ObjectId());
        session.setExpiresAt(expiresAt);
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
