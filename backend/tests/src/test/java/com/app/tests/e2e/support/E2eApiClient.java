package com.app.tests.e2e.support;

import java.util.Map;

/**
 * Transport-agnostic opaque-box REST client abstraction for backend E2E suites.
 * Implementations wrap either {@code MockMvc} (in-process) or {@code java.net.http.HttpClient} (live HTTP).
 */
public interface E2eApiClient {

    E2eResponse demoSignIn(String role);

    E2eResponse switchOrganization(String organizationId);

    E2eResponse createOrganization(String name);

    E2eResponse logout();

    E2eResponse get(String path);

    E2eResponse post(String path, Object body);

    E2eResponse put(String path, Object body);

    E2eResponse delete(String path);

    /**
     * Executes an arbitrary HTTP request with explicit control over headers, cookies,
     * and whether the client's stored session cookie is attached.
     */
    E2eResponse raw(
            String method,
            String path,
            Object body,
            Map<String, String> headers,
            Map<String, String> cookies,
            boolean includeSessionCookie);

    void clearCookies();

    String sessionCookieValue();

    /**
     * Creates a new independent client session sharing the same underlying server/MockMvc instance.
     */
    E2eApiClient newSession();
}
