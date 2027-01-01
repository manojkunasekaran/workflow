package com.app.tests.e2e.support;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * {@link E2eApiClient} implementation backed by JDK {@link HttpClient} for live HTTP execution
 * when {@code E2E_API_BASE_URL} is configured.
 */
public class HttpE2eApiClient implements E2eApiClient {

    private static final String SESSION_COOKIE_NAME = "workflow";
    private static final Set<String> UNSAFE_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");

    private final String baseOrigin;
    private final String baseUrl;
    private final ObjectMapper objectMapper;
    private final CookieManager cookieManager;
    private final HttpClient httpClient;

    public HttpE2eApiClient(String baseUrl, ObjectMapper objectMapper) {
        String trimmed = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.baseUrl = trimmed;
        URI parsed = URI.create(trimmed);
        int port = parsed.getPort();
        String portSuffix = (port > 0) ? (":" + port) : "";
        this.baseOrigin = parsed.getScheme() + "://" + parsed.getHost() + portSuffix;
        this.objectMapper = objectMapper;
        this.cookieManager = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        this.httpClient = HttpClient.newBuilder()
                .cookieHandler(this.cookieManager)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    @Override
    public E2eResponse demoSignIn(String role) {
        return post("/rest/auth/demo/sign-in", Map.of("role", role));
    }

    @Override
    public E2eResponse switchOrganization(String organizationId) {
        return post("/rest/auth/session/organization", Map.of("organizationId", organizationId));
    }

    @Override
    public E2eResponse createOrganization(String name) {
        return post("/rest/admin/organizations", Map.of("name", name));
    }

    @Override
    public E2eResponse logout() {
        E2eResponse response = post("/rest/auth/logout", null);
        clearCookies();
        return response;
    }

    @Override
    public E2eResponse get(String path) {
        return raw("GET", path, null, Map.of(), Map.of(), true);
    }

    @Override
    public E2eResponse post(String path, Object body) {
        return raw("POST", path, body, Map.of(), Map.of(), true);
    }

    @Override
    public E2eResponse put(String path, Object body) {
        return raw("PUT", path, body, Map.of(), Map.of(), true);
    }

    @Override
    public E2eResponse delete(String path) {
        return raw("DELETE", path, null, Map.of(), Map.of(), true);
    }

    @Override
    public E2eResponse raw(
            String method,
            String path,
            Object body,
            Map<String, String> headers,
            Map<String, String> cookies,
            boolean includeSessionCookie) {
        String upperMethod = method.toUpperCase(Locale.ROOT);
        URI targetUri = URI.create(resolveUrl(path));

        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(targetUri)
                    .timeout(Duration.ofSeconds(30));

            if (UNSAFE_METHODS.contains(upperMethod)
                    && (headers == null || (!containsHeaderIgnoreCase(headers, "Origin") && !headers.containsKey("__OMIT_ORIGIN__")))) {
                builder.header("Origin", baseOrigin);
            }

            if (headers != null) {
                for (Map.Entry<String, String> entry : headers.entrySet()) {
                    if ("__OMIT_ORIGIN__".equals(entry.getKey())) {
                        continue;
                    }
                    if (entry.getValue() != null) {
                        builder.header(entry.getKey(), entry.getValue());
                    }
                }
            }

            HttpClient clientToUse = this.httpClient;
            if (!includeSessionCookie || (cookies != null && !cookies.isEmpty())) {
                // Build a one-off cookie header without mutating the shared CookieManager
                clientToUse = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(10))
                        .build();
                Map<String, String> effectiveCookies = new LinkedHashMap<>();
                if (includeSessionCookie) {
                    for (HttpCookie c : cookieManager.getCookieStore().getCookies()) {
                        effectiveCookies.put(c.getName(), c.getValue());
                    }
                }
                if (cookies != null) {
                    effectiveCookies.putAll(cookies);
                }
                if (!effectiveCookies.isEmpty()) {
                    StringBuilder cookieHeader = new StringBuilder();
                    effectiveCookies.forEach((k, v) -> {
                        if (!cookieHeader.isEmpty()) {
                            cookieHeader.append("; ");
                        }
                        cookieHeader.append(k).append("=").append(v);
                    });
                    builder.header("Cookie", cookieHeader.toString());
                }
            }

            if (body != null) {
                String jsonPayload = (body instanceof String str)
                        ? str
                        : objectMapper.writeValueAsString(body);
                if (headers == null || !containsHeaderIgnoreCase(headers, "Content-Type")) {
                    builder.header("Content-Type", "application/json");
                }
                builder.method(upperMethod, HttpRequest.BodyPublishers.ofString(jsonPayload, StandardCharsets.UTF_8));
            } else if ("POST".equals(upperMethod) || "PUT".equals(upperMethod) || "PATCH".equals(upperMethod)) {
                builder.method(upperMethod, HttpRequest.BodyPublishers.noBody());
            } else {
                builder.method(upperMethod, HttpRequest.BodyPublishers.noBody());
            }

            HttpResponse<String> response = clientToUse.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            Map<String, String> parsedCookies = new LinkedHashMap<>();
            List<String> setCookies = response.headers().allValues("Set-Cookie");
            for (String sc : setCookies) {
                String first = sc.split(";", 2)[0];
                int eq = first.indexOf('=');
                if (eq > 0) {
                    parsedCookies.put(first.substring(0, eq).trim(), first.substring(eq + 1).trim());
                }
            }

            return new E2eResponse(
                    response.statusCode(),
                    response.body(),
                    response.headers().map(),
                    parsedCookies,
                    objectMapper);
        } catch (Exception ex) {
            throw new RuntimeException("HTTP request failed: " + upperMethod + " " + targetUri, ex);
        }
    }

    @Override
    public void clearCookies() {
        cookieManager.getCookieStore().removeAll();
    }

    @Override
    public String sessionCookieValue() {
        return cookieManager.getCookieStore().getCookies().stream()
                .filter(c -> SESSION_COOKIE_NAME.equals(c.getName()))
                .map(HttpCookie::getValue)
                .findFirst()
                .orElse(null);
    }

    @Override
    public E2eApiClient newSession() {
        return new HttpE2eApiClient(baseUrl, objectMapper);
    }

    private String resolveUrl(String path) {
        String normalized = path.startsWith("/") ? path : "/" + path;
        if (baseUrl.endsWith("/rest") && (normalized.equals("/rest") || normalized.startsWith("/rest/"))) {
            return baseUrl + normalized.substring("/rest".length());
        }
        return baseUrl + normalized;
    }

    private boolean containsHeaderIgnoreCase(Map<String, String> headers, String target) {
        for (String key : headers.keySet()) {
            if (key != null && key.equalsIgnoreCase(target)) {
                return true;
            }
        }
        return false;
    }
}
