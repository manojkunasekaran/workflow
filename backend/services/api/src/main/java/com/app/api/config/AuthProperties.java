package com.app.api.config;

import com.app.common.auth.AuthMode;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@Data
@Component
@ConfigurationProperties(prefix = "workflow.auth")
public class AuthProperties {

    private AuthMode mode = AuthMode.DEMO;

    private String sessionCookieName = "workflow";
    private Duration sessionTtl = Duration.ofDays(30);
    private String oauthStateCookieName = "workflow_oauth_state";

    /** Short-lived cookie that carries the PKCE code_verifier between sign-in redirect and callback. */
    private String oauthPkceCookieName = "workflow_oauth_verifier";
    /** Lifetime of the OAuth state and PKCE cookies. */
    private Duration oauthStateTtl = Duration.ofMinutes(10);

    /**
     * When true, the first OAuth user created in an empty database becomes platform admin.
     * Off by default: use {@code platformAdminEmails} (verified emails only) instead.
     */
    private boolean bootstrapFirstUserAsPlatformAdmin = false;

    private CookieSettings cookie = new CookieSettings();

    private Oauth oauth = new Oauth();

    private List<String> platformAdminEmails = new ArrayList<>();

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
        return mode == AuthMode.OAUTH && oauth.clientId != null && !oauth.clientId.isBlank();
    }

    public boolean isDemoSignInAvailable() {
        return mode == AuthMode.DEMO;
    }
}
