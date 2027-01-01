package com.app.api.service.poll;

import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.common.exception.ValidationException;
import com.app.common.net.OutboundUrlGuard;
import com.app.common.model.trigger.PollHttpConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PollHttpExecutorTest {

    private static final String SECRET = "synthetic-audit-credential-do-not-record";
    private final WorkflowSecurityProperties securityProperties = new WorkflowSecurityProperties();
    private final PollHttpExecutor executor = new PollHttpExecutor(
            new ObjectMapper(), securityProperties);
    private HttpServer server;
    private HttpServer redirectTarget;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
        if (redirectTarget != null) {
            redirectTarget.stop(0);
        }
    }

    @Test
    void rejectedUpstreamBodyAndHeadersDoNotBecomeFailureEvidence() throws IOException {
        String url = fixture(401, "{\"nested\":{\"apiKey\":\"" + SECRET + "\"}}", "\"" + SECRET + "\"");
        PollHttpResult result = executor.execute(config(url), "org-a");

        assertFalse(result.isSuccess());
        assertEquals(401, result.getStatusCode());
        assertEquals(PollHttpResult.FailureReason.HTTP_STATUS, result.getFailureReason());
        assertEquals("HTTP 401", result.getError());
        assertNull(result.getBody());
        assertNull(result.getRawBody());
        assertNull(result.getEtag());
        assertFalse(result.toString().contains(SECRET));
    }

    @Test
    void unsuccessfulNonErrorStatusAlsoOmitsResponseBody() throws IOException {
        // No Location header: the local server's 307 must not cause a request elsewhere.
        PollHttpResult result = executor.execute(config(fixture(307, SECRET, null)), "org-a");

        assertFalse(result.isSuccess());
        assertEquals("HTTP 307", result.getError());
        assertEquals(307, result.getStatusCode());
        assertNull(result.getRawBody());
        assertNull(result.getBody());
    }

    @Test
    void successfulWorkflowDataRemainsAvailableButNotInDiagnosticString() throws IOException {
        String body = "{\"nested\":{\"value\":\"" + SECRET + "\"}}";
        String etag = "\"" + SECRET + "\"";
        PollHttpResult result = executor.execute(config(fixture(200, body, etag)), "org-a");

        assertTrue(result.isSuccess());
        assertEquals(body, result.getRawBody());
        assertEquals(Map.of("nested", Map.of("value", SECRET)), result.getBody());
        assertEquals(etag, result.getEtag());
        assertNull(result.getError());
        assertFalse(result.toString().contains(SECRET));
    }

    @Test
    void notModifiedPreservesEtagForConditionalPollWithoutRetainingBody() throws IOException {
        String etag = "\"synthetic-etag\"";
        PollHttpResult result = executor.execute(config(fixture(304, "", etag)), "org-a", etag);

        assertTrue(result.isSuccess());
        assertTrue(result.isNotModified());
        assertEquals(304, result.getStatusCode());
        assertEquals(etag, result.getEtag());
        assertNull(result.getError());
        assertNull(result.getBody());
        assertNull(result.getRawBody());
    }

    @Test
    void networkExceptionWithNestedCauseAndQueryIsClassifiedWithoutEcho() {
        PollHttpExecutor simulated = spy(executor);
        RestTemplate transport = mock(RestTemplate.class);
        String url = "http://8.8.8.8:1/?token=" + SECRET;
        URI uri = URI.create(url); // Only the mocked transport receives this URI.
        doReturn(transport).when(simulated).restTemplateFor(any(PollHttpConfig.class));
        when(transport.exchange(eq(uri), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                .thenThrow(new ResourceAccessException("Network failed: " + url,
                        new IOException("nested secret " + SECRET + "\r\ninjected")));

        PollHttpResult result = simulated.execute(config(url), "org-a");

        assertFalse(result.isSuccess());
        assertEquals(PollHttpResult.FailureReason.NETWORK_FAILURE, result.getFailureReason());
        assertEquals("Network request failed", result.getError());
        assertNull(result.getBody());
        assertNull(result.getRawBody());
        assertFalse(result.toString().contains(SECRET));
        verify(transport).exchange(eq(uri), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class));
    }

    @Test
    void malformedDestinationAndOutOfRangeStatusFallBackToFixedClassification() {
        // The guard rejects malformed destination syntax before credential resolution.
        PollHttpResult result = executor.execute(config("http://127.0.0.1:1/{" + SECRET + "}"), "org-a");
        assertFalse(result.isSuccess());
        assertEquals(PollHttpResult.FailureReason.DESTINATION_DENIED, result.getFailureReason());
        assertEquals("Outbound destination is not allowed", result.getError());
        assertFalse(result.toString().contains(SECRET));
        assertEquals("Poll HTTP URL is required", executor.execute(null, "org-a").getError());
        assertEquals("HTTP request failed", PollHttpResult.builder()
                .statusCode(Integer.MAX_VALUE).failureReason(PollHttpResult.FailureReason.HTTP_STATUS)
                .build().getError());
    }

    @Test
    void defaultPolicyDeniesPrivateMetadataUserInfoAndNonHttpBeforeCredentialsOrTransport() {
        PollHttpExecutor checked = spy(executor);
        assertFalse(securityProperties.isAllowPrivateOutbound());
        for (String rejected : List.of(
                "http://127.0.0.1/", "http://10.0.0.5/", "http://172.31.0.1/",
                "http://192.168.0.1/", "http://169.254.169.254/", "http://100.100.100.200/",
                "http://metadata.google.internal/", "http://localhost./", "http://[::1]/",
                "http://[fc00::1]/", "https://user:" + SECRET + "@8.8.8.8/",
                "file:///tmp/synthetic", "ftp://8.8.8.8/")) {
            PollHttpResult denied = checked.execute(PollHttpConfig.builder().url(rejected).method("GET")
                    .timeoutMs(2000).build(), "org-a");
            assertFalse(denied.isSuccess());
            assertEquals(PollHttpResult.FailureReason.DESTINATION_DENIED, denied.getFailureReason());
            assertEquals("Outbound destination is not allowed", denied.getError());
            assertFalse(denied.toString().contains(SECRET));
        }
        verify(checked, never()).restTemplateFor(any(PollHttpConfig.class));
    }

    @Test
    void localOptInFixtureNeverFollowsRedirectsForGetOrPost() throws IOException {
        // Only this synthetic local fixture enables the existing isolated-network opt-in.
        securityProperties.setAllowPrivateOutbound(true);
        AtomicInteger redirectHits = new AtomicInteger();
        AtomicInteger initialHits = new AtomicInteger();
        AtomicInteger initialAuthorized = new AtomicInteger();
        redirectTarget = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        redirectTarget.createContext("/sink", exchange -> {
            try (exchange) {
                redirectHits.incrementAndGet();
                exchange.sendResponseHeaders(200, -1);
            }
        });
        redirectTarget.start();

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/redirect", exchange -> {
            try (exchange) {
                initialHits.incrementAndGet();
                if (("Bearer " + SECRET).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    initialAuthorized.incrementAndGet();
                }
                exchange.getResponseHeaders().set("Location",
                        "http://127.0.0.1:" + redirectTarget.getAddress().getPort() + "/sink");
                exchange.sendResponseHeaders("GET".equals(exchange.getRequestMethod()) ? 302 : 307, -1);
            }
        });
        server.start();

        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/redirect";
        for (String method : List.of("GET", "POST")) {
            PollHttpResult denied = executor.execute(PollHttpConfig.builder()
                    .url(url).method(method).headers(Map.of("Authorization", "Bearer " + SECRET))
                    .timeoutMs(2000).build(), "org-a");
            assertFalse(denied.isSuccess());
            assertEquals("GET".equals(method) ? 302 : 307, denied.getStatusCode());
            assertNull(denied.getRawBody());
        }
        assertEquals(2, initialHits.get());
        assertEquals(2, initialAuthorized.get());
        assertEquals(0, redirectHits.get());
    }

    @Test
    void validDestinationUsesExactlyValidatedUriRatherThanStringExpansion() {
        PollHttpExecutor checked = spy(executor);
        RestTemplate transport = mock(RestTemplate.class);
        String url = "https://8.8.8.8/path?value=%2F%3F";
        URI approved = URI.create(url);
        doReturn(transport).when(checked).restTemplateFor(any(PollHttpConfig.class));
        when(transport.exchange(eq(approved), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok("ok"));

        PollHttpResult result = checked.execute(config(url), "org-a");

        assertTrue(result.isSuccess());
        assertEquals("ok", result.getRawBody());
        verify(transport).exchange(eq(approved), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class));
    }

    @Test
    void retryPreflightDenialStopsNextAttemptAndDoesNotResolveCredentialAgain() {
        PollHttpExecutor checked = spy(executor);
        RestTemplate transport = mock(RestTemplate.class);
        String url = "https://synthetic.invalid/poll";
        URI approved = URI.create(url);
        doReturn(transport).when(checked).restTemplateFor(any(PollHttpConfig.class));
        when(transport.exchange(eq(approved), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                .thenThrow(new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE));
        try (MockedStatic<OutboundUrlGuard> guard = mockStatic(OutboundUrlGuard.class)) {
            guard.when(() -> OutboundUrlGuard.requireAllowed(url, false))
                    .thenReturn(approved, approved)
                    .thenThrow(new ValidationException("synthetic DNS change " + SECRET));
            PollHttpResult denied = checked.execute(PollHttpConfig.builder().url(url).method("GET")
                    .timeoutMs(2000).build(), "org-a");

            assertFalse(denied.isSuccess());
            assertEquals(PollHttpResult.FailureReason.DESTINATION_DENIED, denied.getFailureReason());
            assertEquals("Outbound destination is not allowed", denied.getError());
            assertFalse(denied.toString().contains(SECRET));
            guard.verify(() -> OutboundUrlGuard.requireAllowed(url, false), times(3));
            verify(transport, times(1)).exchange(eq(approved), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class));
        }
    }

    @Test
    void storedCredentialIsRejectedEvenWithExplicitLoopbackOptInBeforeAnyTransport() throws IOException {
        String url = fixture(200, "unused", null);
        PollHttpExecutor checked = spy(executor);
        for (String reference : List.of("saved", " ", "{{reference}}")) {
            PollHttpResult denied = checked.execute(PollHttpConfig.builder()
                    .url(url).method("GET").credentialId(reference).build(), "org-a");
            assertFalse(denied.isSuccess());
            assertEquals(PollHttpResult.FailureReason.UNBOUND_CREDENTIAL, denied.getFailureReason());
            assertNull(denied.getRawBody());
        }
        verify(checked, never()).restTemplateFor(any());
    }

    private PollHttpConfig config(String url) {
        return PollHttpConfig.builder().url(url).method("GET").timeoutMs(2000).build();
    }

    private String fixture(int status, String body, String etag) throws IOException {
        // Test-only opt-in scoped to this synthetic loopback server.
        securityProperties.setAllowPrivateOutbound(true);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/test", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                if (etag != null) {
                    exchange.getResponseHeaders().add("ETag", etag);
                }
                exchange.getResponseHeaders().add("X-Synthetic-Secret", SECRET);
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, status == 304 ? -1 : bytes.length);
                if (status != 304) {
                    exchange.getResponseBody().write(bytes);
                }
            }
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/test?token=" + SECRET;
    }
}
