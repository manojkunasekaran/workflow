package com.app.api.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.Locale;
import java.util.regex.Pattern;

/** Exact external landing transport, before generic CORS and rate/session middleware. */
public final class ExternalTestShareTransportFilter extends OncePerRequestFilter {
    public static final String PREFIX = "/forms/public/test-share/landing";
    private static final String ACCEPTED = ExternalTestShareTransportFilter.class.getName() + ".accepted";
    private static final Object ACCEPTED_MARKER = new Object();
    private static final Pattern SLUG = Pattern.compile("[a-z0-9-]{1,128}");
    // 32-byte unpadded Base64URL encoding has 43 characters; last two bits must be zero.
    private static final Pattern AUTH = Pattern.compile("TestFormShare [A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]");
    private final String origin;

    public ExternalTestShareTransportFilter(String configuredOrigin) {
        origin = normalizeOrigin(configuredOrigin);
        if (origin == null || !origin.equals(configuredOrigin))
            throw new IllegalStateException("External TEST form HTTPS origin is not configured");
    }

    static String normalizeOrigin(String value) {
        if (value == null || value.length() > 512) return null;
        try {
            URI uri = new URI(value);
            if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                    || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || (uri.getRawPath() != null && !uri.getRawPath().isEmpty())
                    || uri.getPort() == 0 || uri.getPort() > 65535) return null;
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            String authority = host + (uri.getPort() == -1 ? "" : ":" + uri.getPort());
            if (!authority.equalsIgnoreCase(uri.getRawAuthority())) return null;
            return "https://" + host + (uri.getPort() == -1 || uri.getPort() == 443 ? "" : ":" + uri.getPort());
        } catch (URISyntaxException invalid) {
            return null;
        }
    }

    /** Raw path matching is intentionally strict; MVC aliases cannot grant acceptance. */
    public static boolean isRoute(HttpServletRequest request) {
        String path = stripContextPath(request);
        return path.equals(PREFIX) || path.startsWith(PREFIX + "/");
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !isRoute(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        headers(response);
        String path = stripContextPath(request);
        if (!path.startsWith(PREFIX + "/") || !SLUG.matcher(path.substring(PREFIX.length() + 1)).matches()) {
            reject(response, 404);
            return;
        }
        if (!"GET".equals(request.getMethod())) {
            response.setHeader("Allow", "GET");
            reject(response, 405);
            return;
        }
        // The servlet must have verified secure transport (native TLS or a configured
        // trusted-proxy mechanism). Never accept a raw caller X-Forwarded-Proto alone.
        String host = single(request, "Host");
        String serverName = request.getServerName();
        if (serverName != null && serverName.contains(":") && !serverName.startsWith("[")) serverName = "[" + serverName + "]";
        String servletOrigin = serverName == null ? null
                : normalizeOrigin("https://" + serverName + ":" + request.getServerPort());
        if (!request.isSecure() || !"https".equalsIgnoreCase(request.getScheme()) || host == null
                || !origin.equals(normalizeOrigin("https://" + host)) || !origin.equals(servletOrigin)) {
            reject(response, 503);
            return;
        }
        String suppliedOrigin = single(request, "Origin");
        String fetchSite = single(request, "Sec-Fetch-Site");
        if ((present(request, "Origin") && !origin.equals(normalizeOrigin(suppliedOrigin)))
                || (present(request, "Sec-Fetch-Site") && !"same-origin".equals(fetchSite))
                || present(request, "Referer") || present(request, "Referrer")
                || present(request, "Cookie") || (request.getCookies() != null && request.getCookies().length != 0)) {
            reject(response, 403);
            return;
        }
        try {
            if (request.getQueryString() != null || present(request, "Transfer-Encoding") || present(request, "Content-Encoding")
                    || present(request, "Content-Type") || request.getContentLengthLong() > 0
                    || (present(request, "Content-Length") && !"0".equals(single(request, "Content-Length")))) {
                reject(response, 400);
                return;
            }
        } catch (RuntimeException invalid) {
            reject(response, 400);
            return;
        }
        String authorization = single(request, "Authorization");
        if (authorization == null || !AUTH.matcher(authorization).matches()) {
            reject(response, 401);
            return;
        }
        // Do not read the request stream, including a possibly unframed HTTP/2 body.
        // Reading even one byte before rate middleware can block a servlet thread.
        // Declared body/framing/content headers are denied above. The route never
        // interprets a body, and activation requires independently verified edge
        // request/read deadlines, body and connection bounds for undeclared streams.
        // Store only a private in-process sentinel; never copy the bearer into request
        // attributes, parameters, logging context or session state.
        request.setAttribute(ACCEPTED, ACCEPTED_MARKER);
        try {
            chain.doFilter(request, response);
        } finally {
            request.removeAttribute(ACCEPTED);
        }
    }

    public static String acceptedBearer(HttpServletRequest request, String slug) {
        if (request.getAttribute(ACCEPTED) != ACCEPTED_MARKER || slug == null || !SLUG.matcher(slug).matches()
                || !stripContextPath(request).equals(PREFIX + "/" + slug)) return null;
        String authorization = single(request, "Authorization");
        return authorization != null && AUTH.matcher(authorization).matches()
                ? authorization.substring("TestFormShare ".length()) : null;
    }

    public static void headers(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Pragma", "no-cache");
        response.setHeader("Expires", "0");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Cross-Origin-Resource-Policy", "same-origin");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("X-Frame-Options", "DENY");
    }

    private static void reject(HttpServletResponse response, int status) throws IOException {
        response.setStatus(status);
        if (status == 401) response.setHeader("WWW-Authenticate", "TestFormShare");
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"message\":\"External TEST form unavailable.\"}");
    }

    private static boolean present(HttpServletRequest request, String name) {
        Enumeration<String> values = request.getHeaders(name);
        return values != null && values.hasMoreElements();
    }

    private static String single(HttpServletRequest request, String name) {
        Enumeration<String> values = request.getHeaders(name);
        if (values == null || !values.hasMoreElements()) return null;
        String value = values.nextElement();
        return values.hasMoreElements() ? null : value;
    }

    private static String stripContextPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String context = request.getContextPath();
        return context != null && !context.isEmpty() && uri.startsWith(context)
                ? uri.substring(context.length()) : uri;
    }
}
