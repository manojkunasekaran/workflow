package com.app.api.policy.edge;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OriginCheckFilterTest {

    private static final String SITE = "app.example.com";

    private static OriginCheckFilter filter(List<String> allowedOrigins) {
        return new OriginCheckFilter(true, "workflow", allowedOrigins, new ObjectMapper());
    }

    /** A cookie-authenticated POST to the API, as Nginx forwards it (context path /rest, Host, X-Forwarded-Proto). */
    private static MockHttpServletRequest cookiePost(String path) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/rest" + path);
        request.setContextPath("/rest");
        request.setCookies(new Cookie("workflow", "session-token"));
        request.addHeader("Host", SITE);
        request.addHeader("X-Forwarded-Proto", "https");
        return request;
    }

    private static MockHttpServletResponse send(OriginCheckFilter filter, MockHttpServletRequest request,
                                                MockFilterChain chain) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, chain);
        return response;
    }

    @Test
    void sameOriginUnsafeRequestPasses() throws Exception {
        MockHttpServletRequest request = cookiePost("/workflows");
        request.addHeader("Origin", "https://" + SITE);
        MockFilterChain chain = new MockFilterChain();

        send(filter(List.of()), request, chain);

        assertNotNull(chain.getRequest());
    }

    @Test
    void foreignOriginUnsafeRequestIsForbiddenWithProblemJson() throws Exception {
        MockHttpServletRequest request = cookiePost("/workflows");
        request.addHeader("Origin", "https://evil.example");
        MockFilterChain chain = new MockFilterChain();

        MockHttpServletResponse response = send(filter(List.of()), request, chain);

        assertNull(chain.getRequest(), "a rejected request must not reach the chain");
        assertEquals(403, response.getStatus());
        assertTrue(response.getContentType().startsWith("application/problem+json"));
        response.getWriter().flush();
        assertTrue(response.getContentAsString(StandardCharsets.UTF_8).contains("\"status\":403"));
    }

    @Test
    void portMustMatchTheRequestAuthority() throws Exception {
        MockHttpServletRequest request = cookiePost("/workflows");
        request.addHeader("Origin", "https://" + SITE + ":8443");
        MockFilterChain chain = new MockFilterChain();

        assertEquals(403, send(filter(List.of()), request, chain).getStatus());
    }

    @Test
    void schemeMustMatchForwardedProto() throws Exception {
        MockHttpServletRequest request = cookiePost("/workflows");
        request.addHeader("Origin", "http://" + SITE);
        MockFilterChain chain = new MockFilterChain();

        assertEquals(403, send(filter(List.of()), request, chain).getStatus());
    }

    @Test
    void refererIsUsedWhenOriginIsAbsent() throws Exception {
        MockHttpServletRequest request = cookiePost("/workflows");
        request.addHeader("Referer", "https://" + SITE + "/workflows/new");
        MockFilterChain chain = new MockFilterChain();

        send(filter(List.of()), request, chain);

        assertNotNull(chain.getRequest());
    }

    @Test
    void unsafeRequestWithoutAnySourceHeaderIsForbidden() throws Exception {
        MockHttpServletRequest request = cookiePost("/workflows");
        MockFilterChain chain = new MockFilterChain();

        assertEquals(403, send(filter(List.of()), request, chain).getStatus());
        assertNull(chain.getRequest());
    }

    @Test
    void configuredAllowedOriginPasses() throws Exception {
        MockHttpServletRequest request = cookiePost("/workflows");
        request.addHeader("Origin", "https://partner.example");
        MockFilterChain chain = new MockFilterChain();

        send(filter(List.of("https://partner.example")), request, chain);

        assertNotNull(chain.getRequest());
    }

    @Test
    void safeMethodsAndRequestsWithoutSessionCookiePass() throws Exception {
        MockHttpServletRequest safe = cookiePost("/workflows");
        safe.setMethod("GET");
        safe.addHeader("Origin", "https://evil.example");
        MockFilterChain safeChain = new MockFilterChain();
        send(filter(List.of()), safe, safeChain);
        assertNotNull(safeChain.getRequest());

        MockHttpServletRequest noCookie = cookiePost("/auth/sign-in");
        noCookie.setCookies();
        noCookie.addHeader("Origin", "https://evil.example");
        MockFilterChain noCookieChain = new MockFilterChain();
        send(filter(List.of()), noCookie, noCookieChain);
        assertNotNull(noCookieChain.getRequest());
    }

    @Test
    void routesWithTheirOwnAuthenticationAreExempt() throws Exception {
        for (String path : List.of("/webhook-events/token/x", "/mcp/tools", "/forms/public/abc", "/actuator/health")) {
            MockHttpServletRequest request = cookiePost(path);
            request.addHeader("Origin", "https://evil.example");
            MockFilterChain chain = new MockFilterChain();
            send(filter(List.of()), request, chain);
            assertNotNull(chain.getRequest(), path);
        }
    }

    @Test
    void disabledFilterPassesEverything() throws Exception {
        OriginCheckFilter disabled = new OriginCheckFilter(false, "workflow", List.of(), new ObjectMapper());
        MockHttpServletRequest request = cookiePost("/workflows");
        request.addHeader("Origin", "https://evil.example");
        MockFilterChain chain = new MockFilterChain();

        send(disabled, request, chain);

        assertNotNull(chain.getRequest());
    }

    @Test
    void sharedSourcePolicyChecksOriginOrRefererAtResolvedIngress() {
        OriginCheckFilter.TrustedOrigins policy = new OriginCheckFilter.TrustedOrigins(List.of("https://partner.example"));
        MockHttpServletRequest request = cookiePost("/forms/public/test/slug/submit");
        request.addHeader("Referer", "https://" + SITE + "/forms");
        assertTrue(policy.allows(request));
        request.addHeader("Origin", "null");
        assertTrue(!policy.allows(request));
        MockHttpServletRequest configured = cookiePost("/forms/public/test/slug/submit");
        configured.addHeader("Origin", "https://partner.example");
        assertTrue(policy.allows(configured));
    }

    @Test
    void allowedOriginsMustBeBareOrigins() {
        assertThrows(IllegalArgumentException.class,
                () -> filter(List.of("https://partner.example/path")));
    }
}
