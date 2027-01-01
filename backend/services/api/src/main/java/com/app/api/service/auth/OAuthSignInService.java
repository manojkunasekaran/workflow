package com.app.api.service.auth;

import com.app.api.config.AuthProperties;
import com.app.common.exception.ValidationException;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.Data;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Map;

/**
 * OAuth 2.0 / OpenID Connect sign-in (authorization code flow with PKCE, RFC 7636).
 *
 * <p>Threat controls: a random {@code state} bound to the browser by a cookie (login CSRF), a PKCE
 * code_verifier kept in an HttpOnly cookie (authorization code interception), the access token sent as a
 * Bearer header (never in a URL). A signed, nonce-bound Google ID token is mandatory before
 * fetching UserInfo; the returned subject/email must match the verified signed identity.
 */
@Service
public class OAuthSignInService {

    private static final String AUTHORIZATION_URL = "https://accounts.google.com/o/oauth2/v2/auth";
    private static final String TOKEN_URL = "https://oauth2.googleapis.com/token";
    private static final String USERINFO_URL = "https://www.googleapis.com/oauth2/v3/userinfo";

    private final AuthProperties authProperties;
    private final Environment environment;
    private final RestTemplate restTemplate;
    private final GoogleOidcIdentityVerifier identityVerifier;

    public OAuthSignInService(AuthProperties authProperties, Environment environment,
                              @Qualifier("oauthSignInRestTemplate") RestTemplate restTemplate) {
        this.authProperties = authProperties;
        this.environment = environment;
        this.restTemplate = restTemplate;
        this.identityVerifier = new GoogleOidcIdentityVerifier(restTemplate);
    }

    public String buildAuthorizationRedirect(HttpServletResponse response) {
        if (!authProperties.isOauthSignInAvailable()) {
            throw new ValidationException("Account sign-in is not available.");
        }
        String state = AuthTokens.newToken();
        String codeVerifier = AuthTokens.newToken();
        Duration ttl = authProperties.getOauthStateTtl();
        AuthCookies.write(response, authProperties, authProperties.getOauthStateCookieName(), state, ttl);
        AuthCookies.write(response, authProperties, authProperties.getOauthPkceCookieName(), codeVerifier, ttl);

        return UriComponentsBuilder.fromUriString(AUTHORIZATION_URL)
                .queryParam("client_id", authProperties.getOauth().getClientId())
                .queryParam("redirect_uri", getCallbackUrl())
                .queryParam("response_type", "code")
                .queryParam("scope", urlEncode("openid email profile"))
                .queryParam("state", state)
                .queryParam("nonce", AuthTokens.oidcNonce(state, codeVerifier))
                .queryParam("code_challenge", AuthTokens.s256Challenge(codeVerifier))
                .queryParam("code_challenge_method", "S256")
                .queryParam("access_type", "online")
                .queryParam("prompt", "select_account")
                .build(true)
                .toUriString();
    }

    public VerifiedOAuthIdentity exchangeCodeAndFetchProfile(
            String code, String state, HttpServletRequest request, HttpServletResponse response) {
        if (!authProperties.isOauthSignInAvailable() || code == null || code.isBlank()
                || code.length() > 4096 || !code.chars().allMatch(c -> c >= 0x21 && c <= 0x7e)) {
            clearSignInCookies(response);
            throw unavailable();
        }
        String codeVerifier = validateState(state, request, response);

        Map<String, String> tokenBody = Map.of(
                "code", code,
                "client_id", authProperties.getOauth().getClientId(),
                "client_secret", authProperties.getOauth().getClientSecret(),
                "redirect_uri", getCallbackUrl(),
                "grant_type", "authorization_code",
                "code_verifier", codeVerifier);

        try {
            @SuppressWarnings("unchecked")
            ResponseEntity<Map> tokenResponse = restTemplate.exchange(
                    TOKEN_URL, HttpMethod.POST, com.app.api.oauth.OAuthHttpForm.postEntity(tokenBody), Map.class);
            Map<String, Object> tokenMap = tokenResponse.getBody();
            if (tokenResponse.getStatusCode().value() != 200 || tokenMap == null
                    || !(tokenMap.get("access_token") instanceof String accessToken)
                    || !GoogleOidcIdentityVerifier.validAccessToken(accessToken)
                    || !(tokenMap.get("id_token") instanceof String idToken)) {
                throw unavailable();
            }
            GoogleOidcIdentityVerifier.Identity signed = identityVerifier.verify(idToken, accessToken,
                    authProperties.getOauth().getClientId(), AuthTokens.oidcNonce(state, codeVerifier));

            HttpHeaders headers = new HttpHeaders();
            headers.setBearerAuth(accessToken);
            ResponseEntity<OAuthUserProfile> userResponse = restTemplate.exchange(
                    USERINFO_URL, HttpMethod.GET, new HttpEntity<>(headers), OAuthUserProfile.class);
            OAuthUserProfile profile = userResponse.getBody();
            // OIDC requires exact sub equality between signed ID token and
            // UserInfo; email also must match before using profile data.
            // UserInfo cannot independently grant verified email status.
            if (userResponse.getStatusCode().value() != 200 || profile == null
                    || !signed.subject().equals(profile.getSub()) || !signed.email().equals(profile.getEmail())) {
                throw unavailable();
            }
            return new VerifiedOAuthIdentity(signed, profile);
        } catch (RuntimeException failure) {
            throw unavailable();
        }
    }

    public String getCallbackUrl() {
        return environment.getProperty("workflow.api.base-url", "http://localhost:8080")
                + "/rest/auth/callback";
    }

    public String getFrontendBaseUrl() {
        return environment.getProperty("workflow.frontend.base-url", "http://localhost:5173");
    }

    /**
     * Checks the state against the cookie in constant time and returns the PKCE verifier.
     * Both cookies are single use and are cleared whatever the outcome.
     */
    private String validateState(String state, HttpServletRequest request, HttpServletResponse response) {
        String expectedState = AuthCookies.read(request, authProperties.getOauthStateCookieName()).orElse(null);
        String codeVerifier = AuthCookies.read(request, authProperties.getOauthPkceCookieName()).orElse(null);
        clearSignInCookies(response);

        if (expectedState == null || codeVerifier == null || !AuthTokens.isCanonicalToken(state)
                || !MessageDigest.isEqual(
                        expectedState.getBytes(StandardCharsets.UTF_8), state.getBytes(StandardCharsets.UTF_8))) {
            throw new ValidationException("Sign-in session expired. Please try again.");
        }
        return codeVerifier;
    }

    public void clearSignInCookies(HttpServletResponse response) {
        AuthCookies.clear(response, authProperties, authProperties.getOauthStateCookieName());
        AuthCookies.clear(response, authProperties, authProperties.getOauthPkceCookieName());
    }

    private static ValidationException unavailable() {
        return new ValidationException("Sign-in could not be completed. Please try again.");
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /**
     * Internal result of the fixed-provider authorization-code exchange. Not a request DTO:
     * only this service can create it after state/PKCE, signed ID token and UserInfo binding checks.
     * The wire DTO below remains separate and no credential or raw token is retained.
     */
    public static final class VerifiedOAuthIdentity {
        private final String subject;
        private final String email;
        private final boolean emailVerified;
        private final String displayName;
        private final String pictureUrl;

        private VerifiedOAuthIdentity(GoogleOidcIdentityVerifier.Identity signed, OAuthUserProfile profile) {
            this.subject = signed.subject();
            this.email = signed.email();
            this.emailVerified = signed.emailVerified() && profile.isEmailVerified();
            this.displayName = profile.getName();
            this.pictureUrl = profile.getPictureUrl();
        }

        String subject() { return subject; }
        String email() { return email; }
        boolean emailVerified() { return emailVerified; }
        String displayName() { return displayName; }
        String pictureUrl() { return pictureUrl; }
        @Override public String toString() { return "VerifiedOAuthIdentity[redacted]"; }
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class OAuthUserProfile {
        private String sub;
        private String email;
        private String name;

        @JsonProperty("picture")
        private String pictureUrl;

        /** The provider's email_verified claim. A missing claim counts as not verified. */
        @JsonProperty("email_verified")
        private boolean emailVerified;
    }
}
