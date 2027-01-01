package com.app.api.policy.edge;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * CSRF defence for cookie-authenticated requests (edge layer, OWASP CSRF prevention "verify origin").
 *
 * <p>For unsafe methods that carry the session cookie, the request must come from its own site: the {@code Origin}
 * header (or {@code Referer} when Origin is absent) must match the request's scheme, host and port, or be listed in
 * {@code workflow.security.allowed-origins}. Anything else gets 403 with an RFC 9457 problem body.
 *
 * <p>Requests without the session cookie are not cookie-authenticated, so there is no ambient authority to forge.
 * Routes with their own authentication (webhook callbacks, MCP, public forms, actuator) are exempt.
 * The signed-in TEST form operation checks the same trusted-origin policy after MVC resolves its route.
 *
 * <p>Behind Nginx the scheme comes from {@code X-Forwarded-Proto} (Nginx sets it from {@code $scheme}) and the
 * authority from {@code Host}. Both headers are only trustworthy because the API port is not published.
 */
public class OriginCheckFilter extends OncePerRequestFilter {

    static final String PROBLEM_JSON = "application/problem+json";

    private static final Set<String> UNSAFE_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");
    private static final List<String> EXEMPT_PREFIXES = List.of("/actuator", "/webhook-events", "/mcp", "/forms/public");

    private final boolean enabled;
    private final String sessionCookieName;
    private final TrustedOrigins trustedOrigins;
    private final ObjectMapper objectMapper;

    public OriginCheckFilter(boolean enabled, String sessionCookieName, Collection<String> allowedOrigins,
                             ObjectMapper objectMapper) {
        this.enabled = enabled;
        this.sessionCookieName = sessionCookieName;
        this.objectMapper = objectMapper;
        this.trustedOrigins = new TrustedOrigins(allowedOrigins);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!enabled || !UNSAFE_METHODS.contains(request.getMethod().toUpperCase(Locale.ROOT))) {
            return true;
        }
        String path = stripContextPath(request);
        for (String prefix : EXEMPT_PREFIXES) {
            if (path.equals(prefix) || path.startsWith(prefix + "/")) {
                return true;
            }
        }
        return sessionCookieValue(request) == null;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (trustedOrigins.allows(request)) {
            chain.doFilter(request, response);
            return;
        }
        writeForbidden(response);
    }

    /**
     * Immutable shared source-origin authority. Cookie-authenticated endpoints
     * that are exempt from this raw-path filter must apply this policy at their
     * actual resolved ingress boundary.
     */
    public static final class TrustedOrigins {
        private final Set<Origin> allowedOrigins;

        public TrustedOrigins(Collection<String> configuredOrigins) {
            Set<Origin> parsed = new HashSet<>();
            for (String configured : configuredOrigins) {
                parsed.add(parseConfiguredOrigin(configured));
            }
            this.allowedOrigins = Set.copyOf(parsed);
        }

        public boolean allows(HttpServletRequest request) {
            Origin source = sourceOrigin(request);
            if (source == null) {
                return false;
            }
            Origin self = requestOrigin(request);
            return source.equals(self) || allowedOrigins.contains(source);
        }
    }

    /** The Origin header, or the Referer when Origin is absent. An opaque origin ("null") is not allowed. */
    static Origin sourceOrigin(HttpServletRequest request) {
        String origin = request.getHeader("Origin");
        if (origin != null) {
            return parseUrlOrigin(origin);
        }
        String referer = request.getHeader("Referer");
        return referer == null ? null : parseUrlOrigin(referer);
    }

    /** The origin the client used to reach this server, as seen after the Nginx proxy. Null if Host is missing or invalid. */
    static Origin requestOrigin(HttpServletRequest request) {
        String host = request.getHeader("Host");
        if (host == null || host.isBlank()) {
            return null;
        }
        String scheme = forwardedProto(request);
        if (scheme == null) {
            scheme = request.getScheme().toLowerCase(Locale.ROOT);
        }
        try {
            URI authority = new URI("//" + host.trim());
            String name = authority.getHost();
            if (name == null || authority.getRawPath().length() > 0 || authority.getRawQuery() != null) {
                return null;
            }
            int port = authority.getPort() == -1 ? defaultPort(scheme) : authority.getPort();
            return new Origin(scheme, name.toLowerCase(Locale.ROOT), port);
        } catch (URISyntaxException e) {
            return null;
        }
    }

    private static String forwardedProto(HttpServletRequest request) {
        String value = request.getHeader("X-Forwarded-Proto");
        if (value == null) {
            return null;
        }
        String first = value.split(",", 2)[0].trim().toLowerCase(Locale.ROOT);
        return "http".equals(first) || "https".equals(first) ? first : null;
    }

    static Origin parseUrlOrigin(String value) {
        try {
            URI uri = new URI(value.trim());
            return fromUri(uri);
        } catch (URISyntaxException e) {
            return null;
        }
    }

    private static Origin parseConfiguredOrigin(String value) {
        try {
            URI uri = new URI(value.trim());
            boolean bareOrigin = (uri.getRawPath() == null || uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))
                    && uri.getRawQuery() == null && uri.getRawFragment() == null;
            Origin origin = fromUri(uri);
            if (origin == null || !bareOrigin) {
                throw new IllegalArgumentException("workflow.security.allowed-origins must be scheme://host[:port]: " + value);
            }
            return origin;
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("workflow.security.allowed-origins has an invalid URL: " + value, e);
        }
    }

    private static Origin fromUri(URI uri) {
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (scheme == null || host == null) {
            return null;
        }
        String normalizedScheme = scheme.toLowerCase(Locale.ROOT);
        if (!"http".equals(normalizedScheme) && !"https".equals(normalizedScheme)) {
            return null;
        }
        int port = uri.getPort() == -1 ? defaultPort(normalizedScheme) : uri.getPort();
        return new Origin(normalizedScheme, host.toLowerCase(Locale.ROOT), port);
    }

    private static int defaultPort(String scheme) {
        return "https".equals(scheme) ? 443 : 80;
    }

    private String sessionCookieValue(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (cookie.getName().equals(sessionCookieName)
                    && cookie.getValue() != null && !cookie.getValue().isEmpty()) {
                return cookie.getValue();
            }
        }
        return null;
    }

    private void writeForbidden(HttpServletResponse response) throws IOException {
        Map<String, Object> problem = new LinkedHashMap<>();
        problem.put("type", "about:blank");
        problem.put("title", "Forbidden");
        problem.put("status", 403);
        problem.put("detail", "Cross-site request rejected: the request origin is not allowed.");
        response.setStatus(403);
        response.setContentType(PROBLEM_JSON);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(objectMapper.writeValueAsString(problem));
    }

    private static String stripContextPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String context = request.getContextPath();
        if (context != null && !context.isEmpty() && uri.startsWith(context)) {
            return uri.substring(context.length());
        }
        return uri;
    }

    /** A scheme, host and effective port. Used for both the request's own origin and the configured allowlist. */
    record Origin(String scheme, String host, int port) {
    }
}
