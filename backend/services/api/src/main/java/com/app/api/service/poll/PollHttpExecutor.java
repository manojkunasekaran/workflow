package com.app.api.service.poll;

import com.app.api.service.auth.CredentialAuthResolver;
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
        return executeRequest(httpConfig, organizationId, lastEtag);
    }

    private PollHttpResult executeRequest(PollHttpConfig httpConfig, String organizationId, String lastEtag) {
        HttpHeaders headers = buildHeaders(httpConfig, lastEtag);
        credentialAuthResolver.applyAuth(httpConfig.getCredentialId(), organizationId, headers);

        Object body = buildBody(httpConfig);
        HttpEntity<Object> requestEntity = new HttpEntity<>(body, headers);
        RestTemplate restTemplate = restTemplateFor(httpConfig);
        HttpMethod method = HttpMethod.valueOf(
                Objects.requireNonNullElse(httpConfig.getMethod(), "GET").toUpperCase());

        long start = System.currentTimeMillis();
        try {
            ResponseEntity<String> response = PollHttpRetryPolicy.executeWithRetry(() ->
                    restTemplate.exchange(httpConfig.getUrl(), method, requestEntity, String.class));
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
                    SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
                    factory.setConnectTimeout(timeout);
                    factory.setReadTimeout(timeout);
                    return factory;
                })
                .build();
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
