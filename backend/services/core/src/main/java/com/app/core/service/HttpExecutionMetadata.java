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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Per-request projection for HTTP and connector execution records. Never mutates
 * the actual wire request. Request metadata is deliberately minimized; workflow
 * response data retains ordinary values while known credentials are masked.
 */
public final class HttpExecutionMetadata {

    public static final String WITHHELD_MESSAGE = "Response withheld to protect credential material";
    private static final String REDACTED = "[REDACTED]";
    private static final Set<String> AUDIT_HEADERS = Set.of(
            "accept", "content-type", "content-length", "content-encoding", "retry-after");

    private final Set<String> configuredSensitiveHeaders = new HashSet<>();
    private final Set<String> knownSecrets = new HashSet<>();

    /** A genuine credential secret, not a public username/client identifier. */
    public void addCredentialValue(String value) {
        rememberSecret(value);
    }

    /** Values of explicitly configured custom credential headers. */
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
                .url(maskDiagnostic(originOnly(url), secrets))
                .method(maskDiagnostic(method, secrets))
                .headers(projectAuditHeaders(headers, secrets))
                // Arbitrary request bodies are not an audit payload. Do not capture them.
                .body(null)
                .timestamp(Instant.now())
                .build();
    }

    public ResponseProjection response(HttpStatusCode status, HttpHeaders headers, Object body) {
        observeSensitiveHeaders(headers);
        Pattern secrets = secretPattern();
        HttpTaskExecutionData.HttpResponseDetails.HttpResponseDetailsBuilder details =
                HttpTaskExecutionData.HttpResponseDetails.builder()
                        .statusCode(status.value())
                        .statusText(status.toString())
                        .headers(projectAuditHeaders(headers, secrets))
                        .timestamp(Instant.now());
        try {
            Object safeBody = redactBody(body, secrets);
            // Workflow outputs are also persisted. Preserve non-sensitive response headers
            // (e.g. pagination links), but never carry known credentials or secret headers.
            Map<String, Object> output = new LinkedHashMap<>();
            output.put("statusCode", status.value());
            output.put("headers", projectWorkflowHeaders(headers, secrets));
            output.put("body", safeBody);
            return new ResponseProjection(details.body(safeBody).build(), output, false);
        } catch (UnsafeResponseDataException ignored) {
            // No partial result: changing keys/types or ambiguously editing a short secret
            // could corrupt workflow behavior. Withhold data and make the failure explicit.
            return new ResponseProjection(details.body(null).build(), Map.of(), true);
        }
    }

    public record ResponseProjection(HttpTaskExecutionData.HttpResponseDetails details,
                                     Map<String, Object> output, boolean withheld) {}

    private boolean isSensitiveHeader(String name) {
        if (name == null) {
            return true;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (configuredSensitiveHeaders.contains(lower)) {
            return true;
        }
        // CORS capability declarations are not credential material (e.g. the boolean
        // Access-Control-Allow-Credentials header). A configured secret still wins above.
        if (lower.startsWith("access-control-")) {
            return false;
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
            // Authentication challenges are omitted as metadata but aren't submitted credentials.
            if (("www-authenticate".equals(lower) || "proxy-authenticate".equals(lower))
                    && !configuredSensitiveHeaders.contains(lower)) {
                return;
            }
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
                int separator = uri.getUserInfo().indexOf(':');
                if (separator >= 0) {
                    rememberSecret(uri.getUserInfo().substring(separator + 1));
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

    private static boolean containsSecret(String value, Pattern secrets) {
        return value != null && secrets != null && secrets.matcher(value).find();
    }

    private static String redactText(String value, Pattern secrets) {
        if (value == null || secrets == null) {
            return value;
        }
        Matcher matcher = secrets.matcher(value);
        StringBuilder safe = new StringBuilder();
        while (matcher.find()) {
            if (matcher.group().length() < 8
                    && ((matcher.start() > 0 && isWord(value.codePointBefore(matcher.start())))
                    || (matcher.end() < value.length() && isWord(value.codePointAt(matcher.end()))))) {
                // A short embedded literal could be an actual credential or coincidental
                // text. Do not leak it, and do not silently corrupt unrelated text either.
                throw new UnsafeResponseDataException();
            }
            matcher.appendReplacement(safe, Matcher.quoteReplacement(REDACTED));
        }
        matcher.appendTail(safe);
        return safe.toString();
    }

    private static boolean isWord(int codePoint) {
        return Character.isLetterOrDigit(codePoint) || codePoint == '_';
    }

    private static String maskDiagnostic(String value, Pattern secrets) {
        try {
            return redactText(value, secrets);
        } catch (UnsafeResponseDataException ignored) {
            // Diagnostic text is optional; omit the whole ambiguous value rather than
            // change it or leak it. The workflow result is handled separately below.
            return REDACTED;
        }
    }

    private Map<String, String> projectAuditHeaders(HttpHeaders headers, Pattern secrets) {
        Map<String, String> result = new LinkedHashMap<>();
        if (headers != null) {
            headers.forEach((name, values) -> {
                if (!isSensitiveHeader(name) && AUDIT_HEADERS.contains(name.toLowerCase(Locale.ROOT))
                        && !containsSecret(name, secrets) && values != null && !values.isEmpty()) {
                    result.put(name, maskDiagnostic(String.join(", ", values), secrets));
                }
            });
        }
        return result;
    }

    private Map<String, String> projectWorkflowHeaders(HttpHeaders headers, Pattern secrets) {
        Map<String, String> result = new LinkedHashMap<>();
        if (headers != null) {
            headers.forEach((name, values) -> {
                if (isSensitiveHeader(name) || values == null || values.isEmpty()) {
                    return;
                }
                if (containsSecret(name, secrets)) {
                    throw new UnsafeResponseDataException();
                }
                result.put(name, redactText(String.join(", ", values), secrets));
            });
        }
        return result;
    }

    private static Object redactBody(Object body, Pattern secrets) {
        if (body == null || secrets == null) {
            return body;
        }
        if (body instanceof String text) {
            return redactText(text, secrets);
        }
        if (body instanceof Map<?, ?> map) {
            Map<String, Object> safe = new LinkedHashMap<>();
            map.forEach((key, value) -> {
                // JSON field names are part of the contract. Never rename or silently
                // overwrite them due to a credential collision.
                if (!(key instanceof String name) || containsSecret(name, secrets)) {
                    throw new UnsafeResponseDataException();
                }
                safe.put(name, redactBody(value, secrets));
            });
            return safe;
        }
        if (body instanceof List<?> values) {
            List<Object> safe = new ArrayList<>(values.size());
            values.forEach(value -> safe.add(redactBody(value, secrets)));
            return safe;
        }
        if (body instanceof Number || body instanceof Boolean) {
            if (containsSecret(String.valueOf(body), secrets)) {
                throw new UnsafeResponseDataException();
            }
            return body;
        }
        // The response parser normally emits only JSON values or a raw string. An
        // unexpected opaque object cannot be inspected safely for known credentials.
        throw new UnsafeResponseDataException();
    }

    private static final class UnsafeResponseDataException extends RuntimeException {
        // Never include the matched value, field name, or payload in the exception.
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
