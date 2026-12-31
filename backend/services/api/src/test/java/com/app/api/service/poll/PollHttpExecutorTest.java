package com.app.api.service.poll;

import com.app.api.service.auth.CredentialAuthResolver;
import com.app.common.model.trigger.PollHttpConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PollHttpExecutorTest {

    private static final String SECRET = "synthetic-audit-credential-do-not-record";
    private final CredentialAuthResolver credentialAuthResolver = mock(CredentialAuthResolver.class);
    private final PollHttpExecutor executor = new PollHttpExecutor(credentialAuthResolver, new ObjectMapper());
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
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
        String url = "http://127.0.0.1:1/?token=" + SECRET;
        doReturn(transport).when(simulated).restTemplateFor(any(PollHttpConfig.class));
        when(transport.exchange(eq(url), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                .thenThrow(new ResourceAccessException("Network failed: " + url,
                        new IOException("nested secret " + SECRET + "\r\ninjected")));

        PollHttpResult result = simulated.execute(config(url), "org-a");

        assertFalse(result.isSuccess());
        assertEquals(PollHttpResult.FailureReason.NETWORK_FAILURE, result.getFailureReason());
        assertEquals("Network request failed", result.getError());
        assertNull(result.getBody());
        assertNull(result.getRawBody());
        assertFalse(result.toString().contains(SECRET));
        verify(transport).exchange(eq(url), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class));
    }

    @Test
    void malformedRequestAndOutOfRangeStatusFallBackToFixedClassification() {
        // URI-template error occurs before any request is sent.
        PollHttpResult result = executor.execute(config("http://127.0.0.1:1/{" + SECRET + "}"), "org-a");
        assertFalse(result.isSuccess());
        assertEquals(PollHttpResult.FailureReason.REQUEST_FAILURE, result.getFailureReason());
        assertEquals("HTTP request failed", result.getError());
        assertFalse(result.toString().contains(SECRET));
        assertEquals("Poll HTTP URL is required", executor.execute(null, "org-a").getError());
        assertEquals("HTTP request failed", PollHttpResult.builder()
                .statusCode(Integer.MAX_VALUE).failureReason(PollHttpResult.FailureReason.HTTP_STATUS)
                .build().getError());
    }

    private PollHttpConfig config(String url) {
        return PollHttpConfig.builder().url(url).method("GET").timeoutMs(2000).build();
    }

    private String fixture(int status, String body, String etag) throws IOException {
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
