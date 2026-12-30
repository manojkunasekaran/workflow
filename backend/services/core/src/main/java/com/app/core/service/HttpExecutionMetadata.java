package com.app.core.service;

import com.app.common.model.task.execution.HttpTaskExecutionData;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;

import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Per-request projection for HTTP and connector execution records. Never mutates
 * the actual wire request. Request metadata is deliberately minimized; workflow
 * response data retains ordinary values while known credentials are masked.
 */
public final class HttpExecutionMetadata {

    private static final String REDACTED = "[REDACTED]";
    private static final Set<String> AUDIT_HEADERS = Set.of(
            "accept", "content-type", "content-length", "content-encoding", "retry-after");

    private final Set<String> configuredSensitiveHeaders = new HashSet<>();
    private final Set<String> knownSecrets = new HashSet<>();

    /** Values resolved from the integration credential, including custom headers. */
    public void addCredentialValues(Collection<String> values) {
        if (values != null) {
            values.forEach(this::rememberSecret);
        }
    }

    public void addSensitiveHeader(String name) {
        if (name != null && !name.isBlank()) {
            configuredSensitiveHeaders.add(name.toLowerCase(Locale.ROOT));
        }
    }

    public HttpTaskExecutionData.HttpRequestDetails request(String url, String method, HttpHeaders headers) {
        observeSensitiveHeaders(headers);
        observeUrlCredentials(url);
        Pattern secrets = secretPattern();
        return HttpTaskExecutionData.HttpRequestDetails.builder()
                .url(redact(originOnly(url), secrets))
                .method(redact(method, secrets))
                .headers(projectHeaders(headers, secrets, true))
                // Arbitrary request bodies are not an audit payload. Do not capture them.
                .body(null)
                .timestamp(Instant.now())
                .build();
    }

    public ResponseProjection response(HttpStatusCode status, HttpHeaders headers, Object body) {
        observeSensitiveHeaders(headers);
        Pattern secrets = secretPattern();
        Object safeBody = redactBody(body, secrets);
        HttpTaskExecutionData.HttpResponseDetails details = HttpTaskExecutionData.HttpResponseDetails.builder()
                .statusCode(status.value())
                .statusText(status.toString())
                .headers(projectHeaders(headers, secrets, true))
                .body(safeBody)
                .timestamp(Instant.now())
                .build();

        // Workflow outputs are also persisted. Preserve non-sensitive response headers
        // (e.g. pagination links), but never carry known credentials or secret headers.
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("statusCode", status.value());
        output.put("headers", projectHeaders(headers, secrets, false));
        output.put("body", safeBody);
        return new ResponseProjection(details, output);
    }

    public record ResponseProjection(HttpTaskExecutionData.HttpResponseDetails details, Map<String, Object> output) {}

    private boolean isSensitiveHeader(String name) {
        if (name == null) {
            return true;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (configuredSensitiveHeaders.contains(lower)) {
            return true;
        }
        String normalized = lower.replace("-", "").replace("_", "");
        return normalized.contains("authorization") || normalized.contains("authenticate")
                || normalized.contains("authentication") || normalized.equals("auth") || normalized.equals("xauth")
                || normalized.equals("token") || normalized.equals("xtoken")
                || normalized.contains("authtoken") || normalized.contains("accesstoken")
                || normalized.contains("refreshtoken") || normalized.contains("sessiontoken")
                || normalized.contains("idtoken") || normalized.contains("csrftoken")
                || normalized.contains("xsrftoken") || normalized.contains("apitoken")
                || normalized.contains("securitytoken") || normalized.contains("sessionid")
                || normalized.contains("apikey") || normalized.contains("accesskey")
                || normalized.contains("authkey") || normalized.contains("clientkey") || normalized.contains("privatekey")
                || normalized.contains("secret") || normalized.contains("password")
                || normalized.contains("credential") || normalized.contains("cookie");
    }

    private void observeSensitiveHeaders(HttpHeaders headers) {
        if (headers == null) {
            return;
        }
        headers.forEach((name, values) -> {
            if (!isSensitiveHeader(name) || values == null) {
                return;
            }
            String lower = name.toLowerCase(Locale.ROOT);
            for (String value : values) {
                rememberSecret(value);
                if (value == null) {
                    continue;
                }
                if ("authorization".equals(lower) || "proxy-authorization".equals(lower)) {
                    // Includes the encoded Basic credential or the bare Bearer token.
                    int separator = value.indexOf(' ');
                    if (separator >= 0) {
                        rememberSecret(value.substring(separator + 1).trim());
                    }
                } else if ("cookie".equals(lower) || "set-cookie".equals(lower)) {
                    String[] parts = value.split(";");
                    int limit = "set-cookie".equals(lower) ? Math.min(parts.length, 1) : parts.length;
                    for (int i = 0; i < limit; i++) {
                        int equals = parts[i].indexOf('=');
                        if (equals >= 0) {
                            rememberSecret(parts[i].substring(equals + 1).trim());
                        }
                    }
                }
            }
        });
    }

    private void observeUrlCredentials(String url) {
        if (url == null) {
            return;
        }
        try {
            URI uri = new URI(url);
            if (uri.getUserInfo() != null) {
                rememberSecret(uri.getUserInfo());
                for (String part : uri.getUserInfo().split(":", 2)) {
                    rememberSecret(part);
                }
            }
            if (uri.getRawQuery() != null) {
                for (String parameter : uri.getRawQuery().split("&")) {
                    int equals = parameter.indexOf('=');
                    if (equals < 0) {
                        continue;
                    }
                    String key = URLDecoder.decode(parameter.substring(0, equals), StandardCharsets.UTF_8);
                    if (isSensitiveHeader(key)) {
                        String encoded = parameter.substring(equals + 1);
                        rememberSecret(encoded);
                        rememberSecret(URLDecoder.decode(encoded, StandardCharsets.UTF_8));
                    }
                }
            }
        } catch (URISyntaxException | IllegalArgumentException ignored) {
            // Invalid/templated URLs are still handled by the actual HTTP client, not this projection.
        }
    }

    private void rememberSecret(String value) {
        if (value == null || value.isBlank()) {
            return;
        }
        knownSecrets.add(value);
        // Common transport representation; this is not a general decoder/DLP system.
        String encoded = URLEncoder.encode(value, StandardCharsets.UTF_8);
        knownSecrets.add(encoded);
        knownSecrets.add(encoded.replace("+", "%20"));
    }

    private Pattern secretPattern() {
        if (knownSecrets.isEmpty()) {
            return null;
        }
        String alternatives = knownSecrets.stream()
                .sorted(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()))
                .map(Pattern::quote)
                .collect(Collectors.joining("|"));
        return Pattern.compile(alternatives);
    }

    private static String redact(String value, Pattern secrets) {
        return value == null || secrets == null ? value : secrets.matcher(value).replaceAll(REDACTED);
    }

    private Map<String, String> projectHeaders(HttpHeaders headers, Pattern secrets, boolean auditOnly) {
        Map<String, String> result = new LinkedHashMap<>();
        if (headers != null) {
            headers.forEach((name, values) -> {
                if (isSensitiveHeader(name) || (auditOnly && !AUDIT_HEADERS.contains(name.toLowerCase(Locale.ROOT)))
                        || values == null || values.isEmpty()) {
                    return;
                }
                String safeName = redact(name, secrets);
                // A dynamic header name containing a known credential must not leak it.
                if (name.equals(safeName)) {
                    result.put(name, redact(String.join(", ", values), secrets));
                }
            });
        }
        return result;
    }

    private static Object redactBody(Object body, Pattern secrets) {
        if (body == null || secrets == null) {
            return body;
        }
        if (body instanceof String text) {
            return redact(text, secrets);
        }
        if (body instanceof Map<?, ?> map) {
            Map<String, Object> safe = new LinkedHashMap<>();
            map.forEach((key, value) -> safe.put(redact(String.valueOf(key), secrets), redactBody(value, secrets)));
            return safe;
        }
        if (body instanceof List<?> values) {
            List<Object> safe = new ArrayList<>(values.size());
            values.forEach(value -> safe.add(redactBody(value, secrets)));
            return safe;
        }
        if (body instanceof Number || body instanceof Boolean) {
            String text = String.valueOf(body);
            if (secrets.matcher(text).matches()) {
                return REDACTED;
            }
        }
        return body;
    }

    private static String originOnly(String url) {
        if (url == null) {
            return null;
        }
        try {
            URI uri = new URI(url);
            if (uri.getScheme() == null || uri.getHost() == null) {
                return REDACTED;
            }
            return new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(), null, null, null).toString();
        } catch (URISyntaxException ex) {
            // Metadata must not alter whether the real HTTP client can send the request.
            return REDACTED;
        }
    }
}
