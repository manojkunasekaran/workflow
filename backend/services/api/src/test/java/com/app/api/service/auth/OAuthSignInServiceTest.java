package com.app.api.service.auth;

import com.app.api.config.AuthProperties;
import com.app.common.auth.AuthMode;
import com.app.common.exception.ValidationException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class OAuthSignInServiceTest {

    private static final String EXPECTED_STATE = "A".repeat(43);
    private static final String PKCE_VERIFIER = "B".repeat(42) + "A";
    private AuthProperties authProperties;
    private RestTemplate restTemplate;
    private OAuthSignInService service;

    @BeforeEach
    void setUp() {
        authProperties = new AuthProperties();
        authProperties.setMode(AuthMode.OAUTH);
        authProperties.getOauth().setClientId("test-client");
        authProperties.getOauth().setClientSecret("synthetic-secret");
        restTemplate = mock(RestTemplate.class);
        service = new OAuthSignInService(authProperties, new MockEnvironment(), restTemplate);
    }

    @Test
    void buildAuthorizationRedirect_sendsS256ChallengeDerivedFromStoredVerifier() {
        MockHttpServletResponse response = new MockHttpServletResponse();

        String url = service.buildAuthorizationRedirect(response);

        String verifier = cookieValue(response, authProperties.getOauthPkceCookieName());
        String state = cookieValue(response, authProperties.getOauthStateCookieName());
        MultiValueMap<String, String> params = UriComponentsBuilder.fromUriString(url).build().getQueryParams();
        assertThat(verifier.length()).isGreaterThanOrEqualTo(43);
        assertThat(params.getFirst("code_challenge")).isEqualTo(AuthTokens.s256Challenge(verifier));
        assertThat(params.getFirst("code_challenge_method")).isEqualTo("S256");
        assertThat(params.getFirst("state")).isEqualTo(state);
        assertThat(params.getFirst("nonce")).isEqualTo(AuthTokens.oidcNonce(state, verifier));
        assertThat(params.getFirst("nonce")).isNotEqualTo(state).isNotEqualTo(verifier);
        assertThat(AuthTokens.oidcNonce(state, AuthTokens.newToken())).isNotEqualTo(params.getFirst("nonce"));
    }

    @Test
    void buildAuthorizationRedirect_setsHttpOnlyCookiesWithStateTtl() {
        MockHttpServletResponse response = new MockHttpServletResponse();

        service.buildAuthorizationRedirect(response);

        String pkceHeader = response.getHeaders(HttpHeaders.SET_COOKIE).stream()
                .filter(h -> h.startsWith(authProperties.getOauthPkceCookieName() + "="))
                .findFirst()
                .orElseThrow();
        assertThat(pkceHeader).contains("HttpOnly").contains("Max-Age=600");
    }

    @Test
    void exchangeCodeAndFetchProfile_rejectsStateMismatchBeforeAnyProviderCall() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setCookies(
                new Cookie(authProperties.getOauthStateCookieName(), EXPECTED_STATE),
                new Cookie(authProperties.getOauthPkceCookieName(), PKCE_VERIFIER));

        assertThatThrownBy(() -> service.exchangeCodeAndFetchProfile(
                "code", "forged-state", request, new MockHttpServletResponse()))
                .isInstanceOf(ValidationException.class);
        verifyNoInteractions(restTemplate);
    }

    @Test
    void userProfile_treatsMissingEmailVerifiedClaimAsNotVerified() throws Exception {
        ObjectMapper mapper = new ObjectMapper();

        OAuthSignInService.OAuthUserProfile missing = mapper.readValue("{\"sub\":\"1\"}",
                OAuthSignInService.OAuthUserProfile.class);
        OAuthSignInService.OAuthUserProfile verified = mapper.readValue("{\"sub\":\"1\",\"email_verified\":true}",
                OAuthSignInService.OAuthUserProfile.class);

        assertThat(missing.isEmailVerified()).isFalse();
        assertThat(verified.isEmailVerified()).isTrue();
    }

    @Test
    void exchangeRequiresSignedIdTokenAndMatchingUserInfoBeforeCreatingIdentity() throws Exception {
        var flow = signedFlow(true, "provider-sub", "provider@example.invalid");
        var identity = flow.service().exchangeCodeAndFetchProfile("code", EXPECTED_STATE,
                proofRequest(), new MockHttpServletResponse());
        assertThat(identity.subject()).isEqualTo("provider-sub");
        assertThat(identity.email()).isEqualTo("provider@example.invalid");
        assertThat(identity.emailVerified()).isTrue();
        assertThat(identity.toString()).doesNotContain("provider-sub", "provider@example.invalid");
        flow.server().verify();
    }

    @Test
    void userInfoCannotSubstituteAnotherSubjectOrEmailOrElevateUnverifiedSignedEmail() throws Exception {
        var wrongSubject = signedFlow(true, "other-sub", "provider@example.invalid");
        assertThatThrownBy(() -> wrongSubject.service().exchangeCodeAndFetchProfile("code", EXPECTED_STATE,
                proofRequest(), new MockHttpServletResponse())).isInstanceOf(ValidationException.class).hasNoCause();
        wrongSubject.server().verify();
        var wrongEmail = signedFlow(true, "provider-sub", "other@example.invalid");
        assertThatThrownBy(() -> wrongEmail.service().exchangeCodeAndFetchProfile("code", EXPECTED_STATE,
                proofRequest(), new MockHttpServletResponse())).isInstanceOf(ValidationException.class).hasNoCause();
        wrongEmail.server().verify();
        var unverified = signedFlow(false, "provider-sub", "provider@example.invalid");
        var identity = unverified.service().exchangeCodeAndFetchProfile("code", EXPECTED_STATE,
                proofRequest(), new MockHttpServletResponse());
        assertThat(identity.emailVerified()).isFalse();
        unverified.server().verify();
    }

    @Test
    void missingIdTokenCannotFallBackToUserInfo() {
        when(restTemplate.exchange(eq("https://oauth2.googleapis.com/token"), eq(HttpMethod.POST),
                any(HttpEntity.class), eq(java.util.Map.class)))
                .thenReturn(ResponseEntity.ok(java.util.Map.of("access_token", "synthetic-token")));
        assertThatThrownBy(() -> service.exchangeCodeAndFetchProfile("code", EXPECTED_STATE,
                proofRequest(), new MockHttpServletResponse())).isInstanceOf(ValidationException.class).hasNoCause();
        verify(restTemplate).exchange(eq("https://oauth2.googleapis.com/token"), eq(HttpMethod.POST),
                any(HttpEntity.class), eq(java.util.Map.class));
        org.mockito.Mockito.verifyNoMoreInteractions(restTemplate);
    }

    @Test
    void wrongNonceRejectsSignedTokenBeforeUserInfoCall() throws Exception {
        var key = GoogleOidcTestFixtures.key("fixture-wrong-nonce");
        String idToken = GoogleOidcTestFixtures.signed(key, key.getKeyID(),
                GoogleOidcTestFixtures.claims(java.time.Instant.now(), AuthTokens.newToken()).build());
        var template = new RestTemplate();
        var server = org.springframework.test.web.client.MockRestServiceServer.bindTo(template).build();
        expectTokenAndKeys(server, idToken, GoogleOidcTestFixtures.jwks(key));
        var actual = new OAuthSignInService(authProperties, new MockEnvironment(), template);
        assertThatThrownBy(() -> actual.exchangeCodeAndFetchProfile("code", EXPECTED_STATE,
                proofRequest(), new MockHttpServletResponse())).isInstanceOf(ValidationException.class).hasNoCause();
        server.verify(); // no UserInfo expectation: an extra call fails the test
    }

    private record SignedFlow(OAuthSignInService service,
                              org.springframework.test.web.client.MockRestServiceServer server) {}

    private SignedFlow signedFlow(boolean signedEmailVerified, String userInfoSub, String userInfoEmail) throws Exception {
        var key = GoogleOidcTestFixtures.key("fixture-success");
        var claims = GoogleOidcTestFixtures.claims(java.time.Instant.now(), AuthTokens.oidcNonce(EXPECTED_STATE, PKCE_VERIFIER))
                .claim("email_verified", signedEmailVerified)
                .claim("at_hash", GoogleOidcTestFixtures.accessHash(GoogleOidcTestFixtures.ACCESS)).build();
        String idToken = GoogleOidcTestFixtures.signed(key, key.getKeyID(), claims);
        var template = new RestTemplate();
        var server = org.springframework.test.web.client.MockRestServiceServer.bindTo(template).build();
        expectTokenAndKeys(server, idToken, GoogleOidcTestFixtures.jwks(key));
        String profile = new ObjectMapper().writeValueAsString(java.util.Map.of("sub", userInfoSub,
                "email", userInfoEmail, "email_verified", true, "name", "Provider User"));
        server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo(
                        "https://www.googleapis.com/oauth2/v3/userinfo"))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.method(HttpMethod.GET))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.header(HttpHeaders.AUTHORIZATION,
                        "Bearer " + GoogleOidcTestFixtures.ACCESS))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess(profile,
                        org.springframework.http.MediaType.APPLICATION_JSON));
        return new SignedFlow(new OAuthSignInService(authProperties, new MockEnvironment(), template), server);
    }

    private void expectTokenAndKeys(org.springframework.test.web.client.MockRestServiceServer server,
                                    String idToken, String jwks) throws Exception {
        String tokenBody = new ObjectMapper().writeValueAsString(java.util.Map.of("access_token",
                GoogleOidcTestFixtures.ACCESS, "id_token", idToken));
        server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo("https://oauth2.googleapis.com/token"))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.method(HttpMethod.POST))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess(tokenBody,
                        org.springframework.http.MediaType.APPLICATION_JSON));
        server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo(GoogleOidcIdentityVerifier.JWKS.toString()))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.method(HttpMethod.GET))
                .andExpect(request -> assertThat(request.getHeaders().containsKey(HttpHeaders.AUTHORIZATION)).isFalse())
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess(jwks,
                        org.springframework.http.MediaType.APPLICATION_JSON));
    }

    private MockHttpServletRequest proofRequest() {
        var request = new MockHttpServletRequest();
        request.setCookies(new Cookie(authProperties.getOauthStateCookieName(), EXPECTED_STATE),
                new Cookie(authProperties.getOauthPkceCookieName(), PKCE_VERIFIER));
        return request;
    }

    @Test
    void disabledModeRejectsExchangeEvenWithMatchingStateBeforeProvider() {
        authProperties.setMode(AuthMode.DEMO);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setCookies(
                new Cookie(authProperties.getOauthStateCookieName(), EXPECTED_STATE),
                new Cookie(authProperties.getOauthPkceCookieName(), PKCE_VERIFIER));
        assertThatThrownBy(() -> service.exchangeCodeAndFetchProfile(
                "code", EXPECTED_STATE, request, new MockHttpServletResponse()))
                .isInstanceOf(ValidationException.class);
        verifyNoInteractions(restTemplate);
    }

    @Test
    void duplicateStateOrPkceCookieAndMalformedStateFailBeforeProviderCall() {
        for (boolean duplicateState : new boolean[]{true, false}) {
            var request = new MockHttpServletRequest();
            var response = new MockHttpServletResponse();
            request.setCookies(
                    new Cookie(authProperties.getOauthStateCookieName(), EXPECTED_STATE),
                    new Cookie(authProperties.getOauthPkceCookieName(), PKCE_VERIFIER),
                    new Cookie(duplicateState ? authProperties.getOauthStateCookieName()
                            : authProperties.getOauthPkceCookieName(), ""));
            assertThatThrownBy(() -> service.exchangeCodeAndFetchProfile("code", EXPECTED_STATE, request, response))
                    .isInstanceOf(ValidationException.class);
            assertThat(response.getHeaders(HttpHeaders.SET_COOKIE)).hasSize(2)
                    .allMatch(header -> header.contains("Max-Age=0"));
        }
        var request = new MockHttpServletRequest();
        request.setCookies(new Cookie(authProperties.getOauthStateCookieName(), EXPECTED_STATE),
                new Cookie(authProperties.getOauthPkceCookieName(), PKCE_VERIFIER));
        assertThatThrownBy(() -> service.exchangeCodeAndFetchProfile("code", "A".repeat(42) + "B",
                request, new MockHttpServletResponse())).isInstanceOf(ValidationException.class);
        verifyNoInteractions(restTemplate);
    }

    @Test
    void oauthAuthorizationCookiesAreHostOnlyAndCannotUseLegacyNames() {
        var response = new MockHttpServletResponse();
        service.buildAuthorizationRedirect(response);
        assertThat(response.getHeaders(HttpHeaders.SET_COOKIE)).hasSize(2).allSatisfy(header -> {
            assertThat(header).startsWith("__Host-").contains("Secure", "HttpOnly", "Path=/", "SameSite=Lax");
            assertThat(header).doesNotContain("Domain=");
        });
        var legacy = new MockHttpServletRequest();
        legacy.setCookies(new Cookie("workflow_oauth_state", EXPECTED_STATE),
                new Cookie("workflow_oauth_verifier", PKCE_VERIFIER));
        assertThatThrownBy(() -> service.exchangeCodeAndFetchProfile("code", EXPECTED_STATE,
                legacy, new MockHttpServletResponse())).isInstanceOf(ValidationException.class);
        verifyNoInteractions(restTemplate);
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
