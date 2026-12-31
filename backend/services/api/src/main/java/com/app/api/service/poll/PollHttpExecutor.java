package com.app.api.service.poll;

import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.api.service.auth.CredentialAuthResolver;
import com.app.common.exception.ValidationException;
import com.app.common.net.OutboundUrlGuard;
import com.app.common.model.trigger.PollHttpConfig;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.client.ResourceAccessException;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.time.Duration;
import java.util.Objects;

/**
 * Executes HTTP requests for poll triggers using API RestTemplate and credential auth.
 */
@Component
@RequiredArgsConstructor
public class PollHttpExecutor {

    private final CredentialAuthResolver credentialAuthResolver;
    private final ObjectMapper objectMapper;
    private final WorkflowSecurityProperties securityProperties;

    /**
     * @param organizationId the organization that owns the trigger; credentials are resolved within it
     */
    public PollHttpResult execute(PollHttpConfig httpConfig, String organizationId) {
        return execute(httpConfig, organizationId, null);
    }

    public PollHttpResult execute(PollHttpConfig httpConfig, String organizationId, String lastEtag) {
        if (httpConfig == null || httpConfig.getUrl() == null || httpConfig.getUrl().isBlank()) {
            return PollHttpResult.builder()
                    .success(false)
                    .failureReason(PollHttpResult.FailureReason.URL_REQUIRED)
                    .build();
        }
        // Reject an unapproved target before resolving/refreshing any credential or building a request.
        long start = System.currentTimeMillis();
        URI target;
        try {
            target = OutboundUrlGuard.requireAllowed(httpConfig.getUrl(), securityProperties.isAllowPrivateOutbound());
        } catch (ValidationException e) {
            return failedRequest(PollHttpResult.FailureReason.DESTINATION_DENIED, start);
        }
        return executeRequest(httpConfig, organizationId, lastEtag, target);
    }

    private PollHttpResult executeRequest(PollHttpConfig httpConfig, String organizationId, String lastEtag, URI target) {
        HttpHeaders headers = buildHeaders(httpConfig, lastEtag);
        credentialAuthResolver.applyAuth(httpConfig.getCredentialId(), organizationId, headers);

        Object body = buildBody(httpConfig);
        HttpEntity<Object> requestEntity = new HttpEntity<>(body, headers);
        RestTemplate restTemplate = restTemplateFor(httpConfig);
        HttpMethod method = HttpMethod.valueOf(
                Objects.requireNonNullElse(httpConfig.getMethod(), "GET").toUpperCase());

        long start = System.currentTimeMillis();
        try {
            ResponseEntity<String> response = PollHttpRetryPolicy.executeWithRetry(() -> {
                // Recheck immediately before each attempt, including retries after backoff.
                // This is a preflight only: the HTTP client still resolves the host itself.
                URI approved = OutboundUrlGuard.requireAllowed(target.toString(), securityProperties.isAllowPrivateOutbound());
                return restTemplate.exchange(approved, method, requestEntity, String.class);
            });
            long durationMs = System.currentTimeMillis() - start;

            if (response.getStatusCode() == HttpStatus.NOT_MODIFIED) {
                return PollHttpResult.builder()
                        .success(true)
                        .statusCode(HttpStatus.NOT_MODIFIED.value())
                        .durationMs(durationMs)
                        .notModified(true)
                        .etag(extractEtag(response.getHeaders()))
                        .build();
            }

            if (!response.getStatusCode().is2xxSuccessful()) {
                return failedStatus(response.getStatusCode().value(), durationMs);
            }

            String rawBody = response.getBody();
            Object parsed = parseBody(rawBody);

            return PollHttpResult.builder()
                    .success(true)
                    .statusCode(response.getStatusCode().value())
                    .durationMs(durationMs)
                    .body(parsed)
                    .rawBody(rawBody)
                    .etag(extractEtag(response.getHeaders()))
                    .build();
        } catch (ValidationException e) {
            return failedRequest(PollHttpResult.FailureReason.DESTINATION_DENIED, start);
        } catch (HttpStatusCodeException e) {
            long durationMs = System.currentTimeMillis() - start;
            return failedStatus(e.getStatusCode().value(), durationMs);
        } catch (ResourceAccessException e) {
            return failedRequest(PollHttpResult.FailureReason.NETWORK_FAILURE, start);
        } catch (RuntimeException e) {
            // A client exception can contain the full URI, credentials, and nested provider text.
            // Neither the exception nor the source data is audit evidence.
            return failedRequest(PollHttpResult.FailureReason.REQUEST_FAILURE, start);
        }
    }

    private static PollHttpResult failedStatus(int statusCode, long durationMs) {
        return PollHttpResult.builder()
                .success(false)
                .statusCode(statusCode)
                .durationMs(durationMs)
                .failureReason(PollHttpResult.FailureReason.HTTP_STATUS)
                .build();
    }

    private static PollHttpResult failedRequest(PollHttpResult.FailureReason reason, long start) {
        return PollHttpResult.builder()
                .success(false)
                .durationMs(System.currentTimeMillis() - start)
                .failureReason(reason)
                .build();
    }

    private String extractEtag(HttpHeaders headers) {
        if (headers == null) {
            return null;
        }
        String etag = headers.getETag();
        return etag != null ? etag : null;
    }

    private HttpHeaders buildHeaders(PollHttpConfig httpConfig, String lastEtag) {
        HttpHeaders headers = new HttpHeaders();
        if (httpConfig.getHeaders() != null) {
            httpConfig.getHeaders().forEach(headers::add);
        }
        if (lastEtag != null && !lastEtag.isBlank()) {
            headers.setIfNoneMatch(lastEtag);
        }
        return headers;
    }

    RestTemplate restTemplateFor(PollHttpConfig httpConfig) {
        int timeoutMs = httpConfig.getTimeoutMs() != null ? httpConfig.getTimeoutMs() : 30000;
        Duration timeout = Duration.ofMillis(timeoutMs);
        return new RestTemplateBuilder()
                .requestFactory(() -> {
                    SimpleClientHttpRequestFactory factory = new NoRedirectRequestFactory();
                    // The validated host is a direct target, not an implicit system HTTP proxy.
                    factory.setProxy(Proxy.NO_PROXY);
                    factory.setConnectTimeout(timeout);
                    factory.setReadTimeout(timeout);
                    return factory;
                })
                .build();
    }

    // SimpleClientHttpRequestFactory normally follows GET redirects. Disable them after
    // Spring prepares the connection for every HTTP method, while retaining native TLS checks.
    private static final class NoRedirectRequestFactory extends SimpleClientHttpRequestFactory {
        @Override
        protected void prepareConnection(HttpURLConnection connection, String httpMethod) throws IOException {
            super.prepareConnection(connection, httpMethod);
            connection.setInstanceFollowRedirects(false);
        }
    }

    private Object buildBody(PollHttpConfig httpConfig) {
        if ("GET".equalsIgnoreCase(httpConfig.getMethod())) {
            return null;
        }
        if (httpConfig.getBody() == null || httpConfig.getBody().isBlank()) {
            return null;
        }
        return parseBody(httpConfig.getBody());
    }

    private Object parseBody(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            if (body.trim().startsWith("{") || body.trim().startsWith("[")) {
                return objectMapper.readValue(body, new TypeReference<Object>() {});
            }
        } catch (Exception ignored) {
            // fall through to raw string
        }
        return body;
    }
}
