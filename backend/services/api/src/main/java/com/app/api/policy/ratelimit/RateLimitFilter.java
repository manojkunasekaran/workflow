package com.app.api.policy.ratelimit;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Policy-layer rate limiting. For every non-skipped request it first consumes the per-IP {@code ip-global} ceiling,
 * then the first matching path policy. A denial from either answers 429 with {@code Retry-After} and an RFC 9457
 * problem body. The filter never reads credentials beyond hashing the session cookie for keying, and logs nothing secret.
 */
public class RateLimitFilter extends OncePerRequestFilter {

    static final String PROBLEM_JSON = "application/problem+json";

    private final RateLimitProperties properties;
    private final RateLimitPolicyResolver resolver;
    private final RateLimiter limiter;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;

    public RateLimitFilter(RateLimitProperties properties, RateLimitPolicyResolver resolver,
                           RateLimiter limiter, ObjectMapper objectMapper, MeterRegistry meterRegistry) {
        this.properties = properties;
        this.resolver = resolver;
        this.limiter = limiter;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!properties.isEnabled() || "OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        String path = stripContextPath(request);
        // Exact segment match: a bare prefix would also exempt routes such as "/actuatorX" from limiting.
        return path.equals("/actuator") || path.startsWith("/actuator/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String path = stripContextPath(request);

        // The per-IP ceiling runs before the path policy and even when no path policy matches. Its key is the
        // client IP alone, so rotating cookies or resource ids from one address cannot get fresh buckets.
        if (properties.isIpGlobalEnabled()) {
            String ip = ClientIpResolver.resolve(request, properties.getClientIpHeader());
            RateLimitDecision global = limiter.tryConsume(RateLimitProperties.IP_GLOBAL_POLICY, ip);
            if (!global.allowed()) {
                reject(response, RateLimitProperties.IP_GLOBAL_POLICY, global);
                return;
            }
        }

        Optional<RateLimitRule> match = resolver.resolveForPath(path);
        if (match.isEmpty()) {
            filterChain.doFilter(request, response);
            return;
        }
        RateLimitRule rule = match.get();
        RateLimitDecision decision = limiter.tryConsume(rule.getName(), buildKey(rule, request, path));
        if (decision.allowed()) {
            filterChain.doFilter(request, response);
            return;
        }
        reject(response, rule.getName(), decision);
    }

    String buildKey(RateLimitRule rule, HttpServletRequest request, String path) {
        String ip = ClientIpResolver.resolve(request, properties.getClientIpHeader());
        // A null key type (for example from empty configuration) keys by client IP, the safest default.
        RateLimitKeyType keyType = rule.getKeyType() == null ? RateLimitKeyType.CLIENT_IP : rule.getKeyType();
        switch (keyType) {
            case CLIENT_IP_AND_RESOURCE:
                return ip + '|' + resourceSegment(path);
            case SESSION_OR_CLIENT_IP: {
                String session = sessionCookieValue(request);
                return session != null ? "s:" + sha256(session) : "ip:" + ip;
            }
            case CLIENT_IP:
            default:
                return ip;
        }
    }

    /** First path segment after the policy prefix, e.g. {@code /webhook-events/abc/x} gives {@code abc}. */
    static String resourceSegment(String path) {
        String[] parts = path.split("/");
        // parts[0] is empty (leading slash), parts[1] the prefix, parts[2] the resource.
        return parts.length > 2 ? parts[2] : "";
    }

    private void reject(HttpServletResponse response, String policyName, RateLimitDecision decision)
            throws IOException {
        if (meterRegistry != null) {
            Counter.builder("workflow.ratelimit.rejected").tag("policy", policyName)
                    .register(meterRegistry).increment();
        }
        writeTooManyRequests(response, decision.retryAfterSeconds());
    }

    private String sessionCookieValue(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (cookie.getName().equals(properties.getSessionCookieName())
                    && cookie.getValue() != null && !cookie.getValue().isEmpty()) {
                return cookie.getValue();
            }
        }
        return null;
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private void writeTooManyRequests(HttpServletResponse response, long retryAfterSeconds) throws IOException {
        Map<String, Object> problem = new LinkedHashMap<>();
        problem.put("type", "about:blank");
        problem.put("title", "Too Many Requests");
        problem.put("status", 429);
        problem.put("detail", "Rate limit exceeded. Try again later.");
        response.setStatus(429);
        response.setHeader("Retry-After", Long.toString(retryAfterSeconds));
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
}
