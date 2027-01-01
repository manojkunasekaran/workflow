package com.app.api.service.auth;

import com.app.api.config.AuthProperties;
import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.api.policy.edge.OriginCheckConfig;
import com.app.api.service.WorkflowSourceWriteGuard;
import com.app.common.auth.AuthMode;
import com.app.persistence.repository.AuthSessionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AuthCookiePolicyTest {
    @Test
    void oauthRequiresDistinctHostNamesAndDemoCannotReuseSecureNamespace() {
        AuthProperties properties = new AuthProperties();
        assertThat(properties.getSessionCookieName()).isEqualTo("__Host-workflow");
        assertThat(properties.getOauthStateCookieName()).isEqualTo("__Host-workflow_oauth_state");
        assertThat(properties.getOauthPkceCookieName()).isEqualTo("__Host-workflow_oauth_verifier");
        properties.validatePlatformAdminPolicy();
        properties.setSessionCookieName("workflow");
        assertThatThrownBy(properties::validatePlatformAdminPolicy).isInstanceOf(IllegalStateException.class);
        properties.setSessionCookieName("__Host-workflow_oauth_state");
        assertThatThrownBy(properties::validatePlatformAdminPolicy).isInstanceOf(IllegalStateException.class);
        properties.setSessionCookieName(null);
        properties.setMode(AuthMode.DEMO);
        properties.getCookie().setSecure(false);
        assertThat(properties.getSessionCookieName()).isEqualTo("workflow");
        properties.validatePlatformAdminPolicy();
        properties.setSessionCookieName("__Host-workflow");
        assertThatThrownBy(properties::validatePlatformAdminPolicy).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void sessionEntryPointRejectsLegacyDuplicateAndMalformedCookiesBeforeLookup() {
        AuthProperties properties = new AuthProperties();
        var repository = mock(AuthSessionRepository.class);
        var service = new AuthSessionService(repository, properties, mock(OrganizationMembershipService.class),
                mock(WorkflowSourceWriteGuard.class), java.util.Optional.empty());
        String token = AuthTokens.newToken();
        String name = properties.getSessionCookieName();
        for (Cookie[] cookies : java.util.List.of(
                new Cookie[]{new Cookie("workflow", token)},
                new Cookie[]{new Cookie(name, token), new Cookie(name, "")},
                new Cookie[]{new Cookie(name, ""), new Cookie(name, token)},
                new Cookie[]{new Cookie(name, token), new Cookie(name, token)},
                new Cookie[]{new Cookie(name, "A".repeat(42) + "B")})) {
            var request = new MockHttpServletRequest();
            request.setCookies(cookies);
            assertThat(service.readSessionTokenFromCookie(request)).isEmpty();
        }
        var valid = new MockHttpServletRequest();
        valid.setCookies(new Cookie(name, token), new Cookie("workflow", "untrusted"));
        assertThat(service.readSessionTokenFromCookie(valid)).contains(token);
        verifyNoInteractions(repository);
        var response = new MockHttpServletResponse();
        service.writeSessionCookie(response, token);
        assertThat(response.getHeader("Set-Cookie")).startsWith("__Host-workflow=")
                .contains("HttpOnly", "Secure", "SameSite=Lax", "Path=/").doesNotContain("Domain=");
    }

    @Test
    void registeredCsrfFilterProtectsActualOAuthSessionCookieName() throws Exception {
        AuthProperties auth = new AuthProperties();
        var filter = new OriginCheckConfig().originCheckFilter(new WorkflowSecurityProperties(), auth,
                new ObjectMapper()).getFilter();
        var request = new MockHttpServletRequest("POST", "/auth/session/organization");
        request.setCookies(new Cookie(auth.getSessionCookieName(), AuthTokens.newToken()));
        request.addHeader("Host", "app.example.invalid");
        request.addHeader("Origin", "https://other.example.invalid");
        var response = new MockHttpServletResponse();
        var chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(chain.getRequest()).isNull();
    }
}
