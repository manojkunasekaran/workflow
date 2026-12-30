package com.app.core.executors;

import com.app.common.entity.IntegrationCredential;
import com.app.common.model.task.execution.HttpTaskExecutionData;
import com.app.common.model.task.parameters.HttpTaskParameters;
import com.app.common.model.task.execution.TaskExecutionResult;
import com.app.common.model.task.TaskType;
import com.app.common.model.task.WorkflowTask;
import com.app.core.model.ExecutionContext;
import com.app.core.service.CredentialProvider;
import com.app.core.service.HttpExecutionMetadata;
import com.app.core.service.TaskExecutor;
import com.app.core.service.VariableResolver;
import com.app.common.entity.WorkflowExecution;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

@Slf4j
@Component
@RequiredArgsConstructor
public class HttpTaskExecutor implements TaskExecutor {

    private final RestTemplate restTemplate;
    private final CredentialProvider credentialProvider;
    private final VariableResolver variableResolver;
    private final ObjectMapper objectMapper;

    @Override
    public boolean canExecute(TaskType taskType) {
        return TaskType.HTTP_TASK == taskType;
    }

    @Override
    public TaskExecutionResult execute(WorkflowTask task, WorkflowExecution execution, ExecutionContext context) {
        log.info("Starting execution of HTTP Task: {}", task.getTaskId());

        if (!(task.getParameters() instanceof HttpTaskParameters params)) {
            throw new IllegalArgumentException("Invalid parameters for HTTP task");
        }

        // Resolve variables in URL
        String url = variableResolver.resolveString(params.getUrl(), context);
        String method = params.getMethod();

        if (url == null || url.isEmpty()) {
            throw new IllegalArgumentException("URL is required for HTTP task");
        }
        if (method == null || method.isEmpty()) {
            throw new IllegalArgumentException("Method is required for HTTP task");
        }

        // Build headers with variable resolution
        HttpHeaders headers = new HttpHeaders();
        if (params.getHeaders() != null) {
            params.getHeaders().forEach((key, value) -> {
                String resolvedKey = variableResolver.resolveString(key, context);
                String resolvedValue = variableResolver.resolveString(value, context);
                headers.add(resolvedKey, resolvedValue);
            });
        }

        HttpExecutionMetadata metadata = new HttpExecutionMetadata();

        // Apply credentials if provided
        String credentialId = params.getCredentialId();
        if (credentialId != null && !credentialId.isEmpty()) {
            String resolvedCredentialId = variableResolver.resolveString(credentialId, context);
            Optional<IntegrationCredential> credentialOpt = credentialProvider.resolveCredential(resolvedCredentialId, null, context);
            if (credentialOpt.isPresent()) {
                IntegrationCredential credential = credentialOpt.get();
                Map<String, String> creds = credential.getCredentials();
                if (creds != null) {
                    if ("BEARER_TOKEN".equals(credential.getType())) {
                        String token = creds.get("token");
                        if (token != null) {
                            metadata.addCredentialValue(token);
                            headers.add(HttpHeaders.AUTHORIZATION, "Bearer " + token);
                        }
                    } else if ("BASIC_AUTH".equals(credential.getType())) {
                        String username = creds.get("username");
                        String password = creds.get("password");
                        if (username != null && password != null) {
                            metadata.addCredentialValue(password);
                            String auth = username + ":" + password;
                            String encoded = java.util.Base64.getEncoder().encodeToString(auth.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                            headers.add(HttpHeaders.AUTHORIZATION, "Basic " + encoded);
                        }
                    } else {
                        // For Custom or unknown types, every supplied value is a credential header.
                        metadata.addCredentialValues(creds.values());
                        creds.forEach((name, value) -> {
                            metadata.addSensitiveHeader(name);
                            headers.add(name, value);
                        });
                    }
                }
                log.info("Applied credentials to HTTP task");
            } else {
                log.warn("Provided HTTP credential was not found or accessible");
            }
        }

        // Resolve body (could be a string with expressions or a Map)
        Object resolvedBody = resolveBody(params.getBody(), context);

        // Keep the actual request unchanged; execution metadata is a separate safe projection.
        HttpTaskExecutionData.HttpRequestDetails requestDetails = metadata.request(url, method.toUpperCase(), headers);

        HttpEntity<Object> requestEntity = new HttpEntity<>(resolvedBody, headers);

        ResponseEntity<String> response;
        try {
            response = restTemplate.exchange(
                    url,
                    HttpMethod.valueOf(Objects.requireNonNull(method.toUpperCase())),
                    requestEntity,
                    String.class);
        } catch (HttpStatusCodeException e) {
            log.warn("HTTP request failed with status: {}", e.getStatusCode().value());

            Object errorBody = parseBody(e.getResponseBodyAsString());

            HttpExecutionMetadata.ResponseProjection safeResponse = metadata.response(
                    e.getStatusCode(), e.getResponseHeaders(), errorBody);

            HttpTaskExecutionData executionData = HttpTaskExecutionData.builder()
                    .request(requestDetails)
                    .response(safeResponse.details())
                    .build();

            return TaskExecutionResult.builder()
                    .status(TaskExecutionResult.Status.FAILED)
                    .errorMessage("HTTP request failed: " + e.getStatusCode()
                            + (safeResponse.withheld() ? "; " + HttpExecutionMetadata.WITHHELD_MESSAGE : ""))
                    .executionData(executionData)
                    .output(safeResponse.output())
                    .build();
        } catch (RestClientException e) {
            log.warn("HTTP request failed with transport error");
            return TaskExecutionResult.builder()
                    .status(TaskExecutionResult.Status.FAILED)
                    .errorMessage("HTTP request failed: transport error")
                    .build();
        }

        // Parse body once for both execution data and output
        Object parsedBody = parseBody(response.getBody());

        HttpExecutionMetadata.ResponseProjection safeResponse = metadata.response(
                response.getStatusCode(), response.getHeaders(), parsedBody);

        HttpTaskExecutionData executionData = HttpTaskExecutionData.builder()
                .request(requestDetails)
                .response(safeResponse.details())
                .build();

        log.info("HTTP Response - Status: {}", response.getStatusCode());

        return TaskExecutionResult.builder()
                .status(safeResponse.withheld() ? TaskExecutionResult.Status.FAILED : TaskExecutionResult.Status.COMPLETED)
                .errorMessage(safeResponse.withheld() ? HttpExecutionMetadata.WITHHELD_MESSAGE : null)
                .executionData(executionData)
                .output(safeResponse.output())
                .build();
    }

    /**
     * Resolve body - handles both string templates and Map objects.
     */
    @SuppressWarnings("unchecked")
    private Object resolveBody(Object body, ExecutionContext context) {
        if (body == null) {
            return null;
        }
        if (body instanceof String) {
            return variableResolver.resolveString((String) body, context);
        }
        if (body instanceof Map) {
            return variableResolver.resolveMap((Map<String, Object>) body, context);
        }
        return body;
    }

    /**
     * Parse response body as JSON if possible, otherwise return raw string.
     */
    private Object parseBody(String body) {
        if (body != null && !body.isEmpty()) {
            try {
                // Try to parse as JSON object or array
                if (body.trim().startsWith("{") || body.trim().startsWith("[")) {
                    return objectMapper.readValue(body, new TypeReference<Object>() {
                    });
                }
            } catch (JsonProcessingException e) {
                // Not valid JSON, return as string
            }
        }
        return body;
    }

}
