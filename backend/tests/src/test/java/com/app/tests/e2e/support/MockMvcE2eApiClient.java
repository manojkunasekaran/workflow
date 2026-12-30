package com.app.tests.e2e.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * {@link E2eApiClient} implementation backed by Spring {@link MockMvc}.
 * Handles {@code /rest} context-path normalization, session cookie persistence ({@code workflow}),
 * and {@code Host}/{@code Origin} headers for {@code OriginCheckFilter}.
 */
public class MockMvcE2eApiClient implements E2eApiClient {

    private static final String CONTEXT_PATH = "/rest";
    private static final String SESSION_COOKIE_NAME = "workflow";
    private static final Set<String> UNSAFE_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");

    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final Map<String, String> cookieJar = new LinkedHashMap<>();

    public MockMvcE2eApiClient(MockMvc mockMvc, ObjectMapper objectMapper) {
        this.mockMvc = mockMvc;
        this.objectMapper = objectMapper;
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
        cookieJar.remove(SESSION_COOKIE_NAME);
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
        String normalizedUri = normalizePath(path);

        try {
            MockHttpServletRequestBuilder builder = MockMvcRequestBuilders
                    .request(HttpMethod.valueOf(upperMethod), URI.create(normalizedUri))
                    .contextPath(CONTEXT_PATH)
                    .header("Host", "localhost");

            if (UNSAFE_METHODS.contains(upperMethod)
                    && (headers == null || !containsHeaderIgnoreCase(headers, "Origin"))) {
                // Only add default Origin when not explicitly testing Origin omission
                if (headers == null || !headers.containsKey("__OMIT_ORIGIN__")) {
                    builder.header("Origin", "http://localhost");
                }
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

            Map<String, String> effectiveCookies = new LinkedHashMap<>();
            if (includeSessionCookie) {
                effectiveCookies.putAll(cookieJar);
            }
            if (cookies != null) {
                effectiveCookies.putAll(cookies);
            }
            if (!effectiveCookies.isEmpty()) {
                List<Cookie> servletCookies = new ArrayList<>();
                for (Map.Entry<String, String> entry : effectiveCookies.entrySet()) {
                    servletCookies.add(new Cookie(entry.getKey(), entry.getValue()));
                }
                builder.cookie(servletCookies.toArray(new Cookie[0]));
            }

            if (body != null) {
                String jsonPayload = (body instanceof String str)
                        ? str
                        : objectMapper.writeValueAsString(body);
                if (headers == null || !containsHeaderIgnoreCase(headers, HttpHeaders.CONTENT_TYPE)) {
                    builder.contentType(MediaType.APPLICATION_JSON);
                }
                builder.content(jsonPayload.getBytes(StandardCharsets.UTF_8));
            }

            MvcResult result = mockMvc.perform(builder).andReturn();
            MockHttpServletResponse servletResponse = result.getResponse();
            Map<String, String> responseCookies = extractAndUpdateCookies(servletResponse);

            Map<String, List<String>> responseHeaders = new LinkedHashMap<>();
            for (String headerName : servletResponse.getHeaderNames()) {
                responseHeaders.put(headerName, servletResponse.getHeaders(headerName));
            }

            return new E2eResponse(
                    servletResponse.getStatus(),
                    servletResponse.getContentAsString(StandardCharsets.UTF_8),
                    responseHeaders,
                    responseCookies,
                    objectMapper);
        } catch (Exception ex) {
            throw new RuntimeException("MockMvc request failed: " + upperMethod + " " + normalizedUri, ex);
        }
    }

    @Override
    public void clearCookies() {
        cookieJar.clear();
    }

    @Override
    public String sessionCookieValue() {
        return cookieJar.get(SESSION_COOKIE_NAME);
    }

    @Override
    public E2eApiClient newSession() {
        return new MockMvcE2eApiClient(mockMvc, objectMapper);
    }

    private String normalizePath(String path) {
        if (path == null || path.isBlank()) {
            return CONTEXT_PATH;
        }
        String trimmed = path.trim();
        if (trimmed.startsWith(CONTEXT_PATH + "/") || trimmed.equals(CONTEXT_PATH)) {
            return trimmed;
        }
        return trimmed.startsWith("/") ? CONTEXT_PATH + trimmed : CONTEXT_PATH + "/" + trimmed;
    }

    private boolean containsHeaderIgnoreCase(Map<String, String> headers, String target) {
        for (String key : headers.keySet()) {
            if (key != null && key.equalsIgnoreCase(target)) {
                return true;
            }
        }
        return false;
    }

    private Map<String, String> extractAndUpdateCookies(MockHttpServletResponse response) {
        Map<String, String> parsed = new LinkedHashMap<>();
        if (response.getCookies() != null) {
            for (Cookie c : response.getCookies()) {
                if (c.getMaxAge() == 0 || c.getValue() == null || c.getValue().isEmpty()) {
                    cookieJar.remove(c.getName());
                } else {
                    cookieJar.put(c.getName(), c.getValue());
                    parsed.put(c.getName(), c.getValue());
                }
            }
        }
        List<String> setCookies = response.getHeaders(HttpHeaders.SET_COOKIE);
        for (String header : setCookies) {
            String[] parts = header.split(";");
            if (parts.length == 0) {
                continue;
            }
            int eqIdx = parts[0].indexOf('=');
            if (eqIdx <= 0) {
                continue;
            }
            String name = parts[0].substring(0, eqIdx).trim();
            String value = parts[0].substring(eqIdx + 1).trim();
            boolean expired = value.isEmpty();
            for (int i = 1; i < parts.length; i++) {
                String attr = parts[i].trim().toLowerCase(Locale.ROOT);
                if (attr.equals("max-age=0")) {
                    expired = true;
                }
            }
            if (expired) {
                cookieJar.remove(name);
            } else {
                cookieJar.put(name, value);
                parsed.put(name, value);
            }
        }
        return parsed;
    }
}
