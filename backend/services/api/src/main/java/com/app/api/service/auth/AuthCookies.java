package com.app.api.service.auth;

import com.app.api.config.AuthProperties;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;

import java.time.Duration;
import java.util.Optional;

/**
 * Writes and reads the auth cookies (session, OAuth state, PKCE verifier).
 * Every cookie is HttpOnly and uses the flags from {@link AuthProperties.CookieSettings}.
 */
public final class AuthCookies {

    private AuthCookies() {
    }

    /**
     * Sets a cookie. A null {@code maxAge} produces a browser-session cookie.
     *
     * <p>OAuth validates Secure, root Path, SameSite=Lax and a __Host- name at startup.
     * Only explicit local DEMO may use non-Secure cookies.
     */
    public static void write(
            HttpServletResponse response, AuthProperties authProperties, String name, String value, Duration maxAge) {
        AuthProperties.CookieSettings settings = authProperties.getCookie();
        ResponseCookie.ResponseCookieBuilder builder = ResponseCookie.from(name, value)
                .httpOnly(true)
                .secure(settings.isSecure())
                .sameSite(settings.getSameSite())
                .path(settings.getPath());
        if (maxAge != null) {
            builder.maxAge(maxAge);
        }
        response.addHeader(HttpHeaders.SET_COOKIE, builder.build().toString());
    }

    /** Expires the cookie immediately. */
    public static void clear(HttpServletResponse response, AuthProperties authProperties, String name) {
        write(response, authProperties, name, "", Duration.ZERO);
    }

    /** Exactly one canonical token; duplicate names fail closed even if a value is blank. */
    public static Optional<String> read(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return Optional.empty();
        }
        String found = null;
        boolean seen = false;
        for (Cookie cookie : cookies) {
            if (!name.equals(cookie.getName())) {
                continue;
            }
            if (seen || !AuthTokens.isCanonicalToken(cookie.getValue())) {
                return Optional.empty();
            }
            seen = true;
            found = cookie.getValue();
        }
        return Optional.ofNullable(found);
    }
}
