package com.app.api.policy.ratelimit;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Resolves the client address from a proxy header, falling back to the socket address.
 *
 * <p><b>Trust boundary:</b> the header is trusted unconditionally. That is safe only while the API port is never
 * published: Nginx overwrites {@code X-Real-IP} with {@code $remote_addr} on every request, so clients cannot choose
 * the value. If the API is ever reachable without Nginx, a client can spoof its address and bypass the per-IP
 * limits. Do not expose the API port directly. See docs/security/RATE_LIMITING.md.
 */
public final class ClientIpResolver {

    private static final int MAX_LENGTH = 64;

    private ClientIpResolver() {
    }

    public static String resolve(HttpServletRequest request, String headerName) {
        if (headerName != null && !headerName.isBlank()) {
            String value = request.getHeader(headerName);
            if (value != null) {
                // A list ("a, b") means proxies appended; the first entry is the original client.
                String first = value.split(",", 2)[0].trim();
                if (!first.isEmpty()) {
                    return first.length() > MAX_LENGTH ? first.substring(0, MAX_LENGTH) : first;
                }
            }
        }
        String remote = request.getRemoteAddr();
        return remote == null ? "unknown" : remote;
    }
}
