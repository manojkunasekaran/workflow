package com.app.api.config;

import com.app.common.auth.AuthMode;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import jakarta.annotation.PostConstruct;

@Data
@Component
@ConfigurationProperties(prefix = "workflow.auth")
public class AuthProperties {

    private AuthMode mode = AuthMode.OAUTH;

    /** Mode-specific defaults prevent insecure local-demo cookies reaching OAuth. */
    private String sessionCookieName;
    private Duration sessionTtl = Duration.ofDays(30);
    private String oauthStateCookieName;

    /** Short-lived cookie that carries the PKCE code_verifier between sign-in redirect and callback. */
    private String oauthPkceCookieName;
    /** Lifetime of the OAuth state and PKCE cookies. */
    private Duration oauthStateTtl = Duration.ofMinutes(10);

    /**
     * Retained only to detect and reject unsafe legacy configuration.
     * Platform authority is now based on explicitly configured identity pairs.
     */
    private boolean bootstrapFirstUserAsPlatformAdmin = false;

    private CookieSettings cookie = new CookieSettings();

    private Oauth oauth = new Oauth();

    /** Legacy email-only grants are not accepted. */
    private List<String> platformAdminEmails = new ArrayList<>();

    /** Fixed Google subject=verified-email pairs, never a first-login grant. */
    private List<String> platformAdminIdentities = new ArrayList<>();

    @PostConstruct
    public void validatePlatformAdminPolicy() {
        validateSessionPolicy();
        if (bootstrapFirstUserAsPlatformAdmin || (platformAdminEmails != null
                && platformAdminEmails.stream().anyMatch(value -> value != null && !value.isBlank()))) {
            throw new IllegalStateException("Legacy platform administrator configuration is not supported; configure identity pairs.");
        }
        if (platformAdminIdentities == null) {
            throw new IllegalStateException("Invalid platform administrator identity configuration.");
        }
        Set<String> subjects = new HashSet<>();
        Set<String> emails = new HashSet<>();
        for (String identity : platformAdminIdentities) {
            String[] pair = parseIdentityPair(identity);
            if (!subjects.add(pair[0]) || !emails.add(pair[1])) {
                throw new IllegalStateException("Duplicate platform administrator identity configuration.");
            }
        }
    }

    private void validateSessionPolicy() {
        if (mode == null || cookie == null || sessionTtl == null || oauthStateTtl == null
                || sessionTtl.isNegative() || sessionTtl.isZero() || sessionTtl.compareTo(Duration.ofDays(30)) > 0
                || oauthStateTtl.isNegative() || oauthStateTtl.isZero() || oauthStateTtl.compareTo(Duration.ofMinutes(10)) > 0) {
            throw new IllegalStateException("Invalid authentication session configuration.");
        }
        // Google's cross-site top-level callback needs Lax state cookies. Strict
        // breaks login; None loosens the cross-site cookie boundary unnecessarily.
        if (mode == AuthMode.OAUTH && (!cookie.isSecure() || !"Lax".equalsIgnoreCase(cookie.getSameSite())
                || !"/".equals(cookie.getPath()))) {
            throw new IllegalStateException("OAuth requires Secure, SameSite=Lax cookies scoped to /.");
        }
        validateCookieNames();
    }

    public String getSessionCookieName() {
        return effectiveCookieName(sessionCookieName, "workflow");
    }

    public String getOauthStateCookieName() {
        return effectiveCookieName(oauthStateCookieName, "workflow_oauth_state");
    }

    public String getOauthPkceCookieName() {
        return effectiveCookieName(oauthPkceCookieName, "workflow_oauth_verifier");
    }

    private String effectiveCookieName(String configured, String demoDefault) {
        return configured != null ? configured : (mode == AuthMode.OAUTH ? "__Host-" + demoDefault : demoDefault);
    }

    private void validateCookieNames() {
        Set<String> unique = new HashSet<>();
        for (String name : List.of(getSessionCookieName(), getOauthStateCookieName(), getOauthPkceCookieName())) {
            boolean hostPrefixed = name.startsWith("__Host-") && name.length() > "__Host-".length();
            if (!name.matches("[A-Za-z0-9_-]{1,128}") || !unique.add(name)
                    || (mode == AuthMode.OAUTH && !hostPrefixed)
                    || (mode == AuthMode.DEMO && (name.toLowerCase(Locale.ROOT).startsWith("__host-")
                        || name.toLowerCase(Locale.ROOT).startsWith("__secure-")))) {
                throw new IllegalStateException("Invalid or overlapping authentication cookie names.");
            }
        }
    }

    /** Evaluate the current configured pairs; malformed state fails closed. */
    public boolean isConfiguredPlatformAdmin(String subject, String email, boolean verified) {
        if (!verified || subject == null || email == null || mode != AuthMode.OAUTH) return false;
        try {
            validatePlatformAdminPolicy();
            String normalized = email.trim().toLowerCase(Locale.ROOT);
            return platformAdminIdentities.stream().map(AuthProperties::parseIdentityPair)
                    .anyMatch(pair -> pair[0].equals(subject) && pair[1].equals(normalized));
        } catch (IllegalStateException invalid) {
            return false;
        }
    }

    private static String[] parseIdentityPair(String identity) {
        if (identity == null) throw new IllegalStateException("Invalid platform administrator identity configuration.");
        String[] pair = identity.trim().split("=", -1);
        if (pair.length != 2 || !pair[0].matches("[A-Za-z0-9._:-]{1,255}")
                || !pair[1].matches("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+")) {
            throw new IllegalStateException("Invalid platform administrator identity configuration.");
        }
        return new String[] {pair[0], pair[1].toLowerCase(Locale.ROOT)};
    }

    /** Flags applied to every auth cookie (session, OAuth state, PKCE verifier). */
    @Data
    public static class CookieSettings {
        /**
         * Secure flag. Must be set to false while the deployment serves plain HTTP (for example behind
         * Nginx before TLS is enabled), otherwise browsers drop the cookie. Keep true with HTTPS.
         */
        private boolean secure = true;
        private String sameSite = "Lax";
        private String path = "/";
    }

    @Data
    public static class Oauth {
        private String clientId = "";
        private String clientSecret = "";
    }

    public boolean isSignInRequired() {
        return true;
    }

    public boolean isOauthSignInAvailable() {
        return mode == AuthMode.OAUTH && oauth != null && oauth.clientId != null && !oauth.clientId.isBlank()
                && oauth.clientSecret != null && !oauth.clientSecret.isBlank();
    }

    public boolean isDemoSignInAvailable() {
        return mode == AuthMode.DEMO;
    }
}
