package com.app.api.service.auth;

import com.app.api.config.AuthProperties;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;

import java.time.Duration;
import java.util.Arrays;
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
     * <p>Secure must be false while the site is served over plain HTTP (local development or an Nginx
     * front end without TLS), otherwise browsers silently drop the cookie. Keep it true behind HTTPS.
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

    /** Returns the first non-blank value of the named cookie. */
    public static Optional<String> read(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return Optional.empty();
        }
        return Arrays.stream(cookies)
                .filter(c -> name.equals(c.getName()))
                .map(Cookie::getValue)
                .filter(value -> value != null && !value.isBlank())
                .findFirst();
    }
}
