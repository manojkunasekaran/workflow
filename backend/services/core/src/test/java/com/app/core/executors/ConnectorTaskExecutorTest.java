package com.app.core.executors;

import com.app.common.connector.ConnectorAction;
import com.app.common.connector.ConnectorAuthType;
import com.app.common.connector.ConnectorManifest;
import com.app.common.entity.IntegrationCredential;
import com.app.common.model.task.TaskType;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.task.execution.ConnectorTaskExecutionData;
import com.app.common.model.task.execution.TaskExecutionData;
import com.app.common.model.task.execution.TaskExecutionResult;
import com.app.common.entity.WorkflowExecution;
import com.app.common.constant.TaskExecutionStatus;
import com.app.common.model.task.parameters.ConnectorTaskParameters;
import com.app.core.model.ExecutionContext;
import com.app.core.service.CredentialProvider;
import com.app.core.service.ScriptEvaluationService;
import com.app.core.service.VariableResolver;
import com.app.persistence.connector.ConnectorRegistry;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.client.ResourceAccessException;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ConnectorTaskExecutorTest {

    @Mock
    private ConnectorRegistry connectorRegistry;
    @Mock
    private CredentialProvider credentialProvider;
    @Mock
    private VariableResolver variableResolver;
    @Mock
    private RestTemplate restTemplate;
    @Mock
    private ObjectMapper objectMapper;
    @Mock
    private ScriptEvaluationService scriptEvaluationService;

    @InjectMocks
    private ConnectorTaskExecutor executor;

    private ExecutionContext context;
    private WorkflowExecution execution;
    private WorkflowTask task;
    private ConnectorTaskParameters params;
    private ConnectorManifest manifest;
    private ConnectorAction action;
    private IntegrationCredential credential;

    @BeforeEach
    void setUp() {
        execution = new WorkflowExecution();
        context = ExecutionContext.builder()
                .workflowExecutionId("exec-1")
                .workflowVariables(new HashMap<>())
                .taskOutputs(new HashMap<>())
                .build();

        params = new ConnectorTaskParameters();
        params.setConnectorId("slack");
        params.setActionId("post_message");
        params.setCredentialId("cred-1");
        params.setInputs(Map.of("channel", "C123", "text", "Hello"));
        // Use a fast retry delay for tests!
        params.setRetryDelayMs(10L);

        task = new WorkflowTask();
        task.setTaskId("task-1");
        task.setType(TaskType.CONNECTOR_TASK);
        task.setParameters(params);

        action = new ConnectorAction();
        action.setActionId("post_message");
        action.setMethod("POST");
        action.setPath("/chat.postMessage");
        
        manifest = new ConnectorManifest();
        manifest.setConnectorId("slack");
        manifest.setBaseUrl("https://slack.com/api");
        manifest.setAuthType(ConnectorAuthType.BEARER_TOKEN);
        manifest.setActions(List.of(action));

        credential = new IntegrationCredential();
        credential.setId("cred-1");
        credential.setCredentials(Map.of("token", "xoxb-123"));

        lenient().when(connectorRegistry.findAction(anyString(), anyString())).thenReturn(action);
        lenient().when(variableResolver.resolveString(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void canExecute_shouldReturnTrueForConnectorTask() {
        assertThat(executor.canExecute(TaskType.CONNECTOR_TASK)).isTrue();
        assertThat(executor.canExecute(TaskType.HTTP_TASK)).isFalse();
    }

    @Test
    void execute_shouldPerformBasicSuccessRequest() throws Exception {
        when(connectorRegistry.findById("slack")).thenReturn(Optional.of(manifest));
        when(credentialProvider.resolveCredential(eq("cred-1"), eq("slack"), any())).thenReturn(Optional.of(credential));
        when(variableResolver.resolveValue(any(), any(ExecutionContext.class))).thenAnswer(inv -> inv.getArgument(0));
        
        ResponseEntity<String> successResponse = new ResponseEntity<>("{\"ok\":true}", HttpStatus.OK);
        when(restTemplate.exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenReturn(successResponse);
                
        when(objectMapper.readValue(eq("{\"ok\":true}"), any(TypeReference.class))).thenReturn(Map.of("ok", true));

        TaskExecutionResult result = executor.execute(task, execution, context);

        assertThat(result.getStatus()).isEqualTo(TaskExecutionResult.Status.COMPLETED);
        assertThat(result.getExecutionData()).isInstanceOf(ConnectorTaskExecutionData.class);
        ConnectorTaskExecutionData connResult = (ConnectorTaskExecutionData) result.getExecutionData();
        assertThat(connResult.getResponse().getBody()).isEqualTo(Map.of("ok", true));
        assertThat(connResult.getResponse().getStatusCode()).isEqualTo(200);

        verify(restTemplate, times(1)).exchange(
                eq("https://slack.com/api/chat.postMessage"),
                eq(HttpMethod.POST),
                any(HttpEntity.class),
                eq(String.class)
        );
    }

    @Test
    void execute_shouldRetryOn5xxErrors() throws Exception {
        when(connectorRegistry.findById("slack")).thenReturn(Optional.of(manifest));
        when(credentialProvider.resolveCredential(eq("cred-1"), eq("slack"), any())).thenReturn(Optional.of(credential));
        when(variableResolver.resolveValue(any(), any(ExecutionContext.class))).thenAnswer(inv -> inv.getArgument(0));
        
        // 1st attempt: 503
        HttpServerErrorException exception503 = HttpServerErrorException.create(
                HttpStatus.SERVICE_UNAVAILABLE, "Unavailable", HttpHeaders.EMPTY, null, null);
        // 2nd attempt: 200 OK
        ResponseEntity<String> successResponse = new ResponseEntity<>("{\"ok\":true}", HttpStatus.OK);
        
        when(restTemplate.exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenThrow(exception503)
                .thenReturn(successResponse);
                
        when(objectMapper.readValue(eq("{\"ok\":true}"), any(TypeReference.class))).thenReturn(Map.of("ok", true));

        TaskExecutionResult result = executor.execute(task, execution, context);

        assertThat(result.getStatus()).isEqualTo(TaskExecutionResult.Status.COMPLETED);
        verify(restTemplate, times(2)).exchange(anyString(), any(), any(), eq(String.class));
    }

    @Test
    void execute_shouldParseRetryAfterHeaderOn429() throws Exception {
        when(connectorRegistry.findById("slack")).thenReturn(Optional.of(manifest));
        when(credentialProvider.resolveCredential(eq("cred-1"), eq("slack"), any())).thenReturn(Optional.of(credential));
        when(variableResolver.resolveValue(any(), any(ExecutionContext.class))).thenAnswer(inv -> inv.getArgument(0));
        
        HttpHeaders headers = new HttpHeaders();
        // Since test delay is small, let's just make Retry-After 1 second. 
        // In reality, we don't want to block the test for long.
        // The executor parses Retry-After in seconds. Let's use 0 to speed up the test.
        headers.add(HttpHeaders.RETRY_AFTER, "0");
        
        HttpClientErrorException exception429 = HttpClientErrorException.create(
                HttpStatus.TOO_MANY_REQUESTS, "Too Many Requests", headers, null, null);
                
        ResponseEntity<String> successResponse = new ResponseEntity<>("{\"ok\":true}", HttpStatus.OK);
        
        when(restTemplate.exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenThrow(exception429)
                .thenReturn(successResponse);
                
        when(objectMapper.readValue(eq("{\"ok\":true}"), any(TypeReference.class))).thenReturn(Map.of("ok", true));

        TaskExecutionResult result = executor.execute(task, execution, context);

        assertThat(result.getStatus()).isEqualTo(TaskExecutionResult.Status.COMPLETED);
        verify(restTemplate, times(2)).exchange(anyString(), any(), any(), eq(String.class));
    }

    @Test
    void execute_shouldFailFastOnNonRetryable4xx() throws Exception {
        when(connectorRegistry.findById("slack")).thenReturn(Optional.of(manifest));
        when(credentialProvider.resolveCredential(eq("cred-1"), eq("slack"), any())).thenReturn(Optional.of(credential));
        when(variableResolver.resolveValue(any(), any(ExecutionContext.class))).thenAnswer(inv -> inv.getArgument(0));
        
        // 400 Bad Request should NOT be retried
        HttpClientErrorException exception400 = HttpClientErrorException.create(
                HttpStatus.BAD_REQUEST, "Bad Request", HttpHeaders.EMPTY, "invalid_channel".getBytes(StandardCharsets.UTF_8), null);
        
        when(restTemplate.exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenThrow(exception400);

        TaskExecutionResult result = executor.execute(task, execution, context);

        assertThat(result.getStatus()).isEqualTo(TaskExecutionResult.Status.FAILED);
        assertThat(result.getErrorMessage()).contains("400");
        
        // RestTemplate should only be called once!
        verify(restTemplate, times(1)).exchange(anyString(), any(), any(), eq(String.class));
    }

    @Test
    void execute_shouldThrowIfOAuthTokenIsExpired() {
        credential.setTokenType("oauth2");
        credential.setTokenExpiresAt(Instant.now().minusSeconds(3600)); // expired 1 hour ago
        
        when(connectorRegistry.findById("slack")).thenReturn(Optional.of(manifest));
        when(credentialProvider.resolveCredential(eq("cred-1"), eq("slack"), any())).thenReturn(Optional.of(credential));
        when(variableResolver.resolveValue(any(), any(ExecutionContext.class))).thenAnswer(inv -> inv.getArgument(0));

        IllegalStateException exception = assertThrows(IllegalStateException.class, () -> {
            executor.execute(task, execution, context);
        });
        
        assertThat(exception.getMessage()).contains("OAuth2 token for connection").contains("has expired");
        verify(restTemplate, times(0)).exchange(anyString(), any(), any(), eq(String.class));
    }

    @Test
    void execute_shouldExecuteInputScriptIfPresent() throws Exception {
        action.setInputScript("return { mapped: inputs.channel };");
        
        when(connectorRegistry.findById("slack")).thenReturn(Optional.of(manifest));
        when(credentialProvider.resolveCredential(eq("cred-1"), eq("slack"), any())).thenReturn(Optional.of(credential));
        when(variableResolver.resolveValue(any(), any(ExecutionContext.class))).thenAnswer(inv -> inv.getArgument(0));
        
        when(scriptEvaluationService.executeScript(anyString(), anyMap()))
                .thenReturn(new ScriptEvaluationService.ScriptResult(Map.of("mapped", "C123"), (String) null));
                
        ResponseEntity<String> successResponse = new ResponseEntity<>("{\"ok\":true}", HttpStatus.OK);
        when(restTemplate.exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenReturn(successResponse);
                
        when(objectMapper.readValue(eq("{\"ok\":true}"), any(TypeReference.class))).thenReturn(Map.of("ok", true));

        executor.execute(task, execution, context);

        verify(scriptEvaluationService, times(1)).executeScript(eq("return { mapped: inputs.channel };"), anyMap());
    }

    @Test
    void execute_customApiKeyHeaderAndKnownEchoAreExcludedFromPersistedData() throws Exception {
        manifest.setAuthType(ConnectorAuthType.API_KEY);
        manifest.setAuthHeaderName("X-Vendor-Access");
        credential.setCredentials(Map.of("apiKey", "synthetic-vendor-key"));
        manifest.setBaseUrl("https://example.com/private-path?query-secret=");
        when(connectorRegistry.findById("slack")).thenReturn(Optional.of(manifest));
        when(credentialProvider.resolveCredential(eq("cred-1"), eq("slack"), any())).thenReturn(Optional.of(credential));
        when(variableResolver.resolveValue(any(), any(ExecutionContext.class))).thenAnswer(inv -> inv.getArgument(0));
        HttpHeaders responseHeaders = new HttpHeaders();
        responseHeaders.add("X-VENDOR-ACCESS", "synthetic-vendor-key");
        responseHeaders.add("Content-Type", "application/json");
        responseHeaders.add("Set-Cookie", "session=response-session; Secure");
        responseHeaders.add("Link", "page=2");
        when(restTemplate.exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenReturn(new ResponseEntity<>("{\"echo\":true}", responseHeaders, HttpStatus.OK));
        when(objectMapper.readValue(eq("{\"echo\":true}"), any(TypeReference.class)))
                .thenReturn(Map.of("ok", true, "nested", List.of(Map.of("echo", "synthetic-vendor-key", "other", "response-session"))));

        TaskExecutionResult result = executor.execute(task, execution, context);
        ArgumentCaptor<HttpEntity> request = ArgumentCaptor.forClass(HttpEntity.class);
        verify(restTemplate).exchange(eq("https://example.com/private-path?query-secret=/chat.postMessage"),
                eq(HttpMethod.POST), request.capture(), eq(String.class));
        assertThat(request.getValue().getHeaders().getFirst("X-Vendor-Access")).isEqualTo("synthetic-vendor-key");
        assertThat(request.getValue().getBody()).isEqualTo(Map.of("channel", "C123", "text", "Hello"));
        ConnectorTaskExecutionData data = (ConnectorTaskExecutionData) result.getExecutionData();
        assertThat(data.getRequest().getUrl()).isEqualTo("https://example.com");
        assertThat(data.getRequest().getBody()).isNull();
        assertThat(data.getRequest().getHeaders()).isEmpty();
        assertThat(data.getResponse().getHeaders()).containsExactlyEntriesOf(Map.of("Content-Type", "application/json"));
        assertThat(data.getResponse().getBody()).isEqualTo(Map.of("ok", true,
                "nested", List.of(Map.of("echo", "[REDACTED]", "other", "[REDACTED]"))));
        assertThat(result.getOutput().toString()).doesNotContain("synthetic-vendor-key", "response-session", "X-VENDOR-ACCESS", "Set-Cookie");
        @SuppressWarnings("unchecked") Map<String, String> headers = (Map<String, String>) result.getOutput().get("headers");
        assertThat(headers).containsEntry("Link", "page=2");
    }

    @Test
    void execute_transportFailureDoesNotExposeRawRequestUrl() {
        when(connectorRegistry.findById("slack")).thenReturn(Optional.of(manifest));
        when(credentialProvider.resolveCredential(eq("cred-1"), eq("slack"), any())).thenReturn(Optional.of(credential));
        when(variableResolver.resolveValue(any(), any(ExecutionContext.class))).thenAnswer(inv -> inv.getArgument(0));
        when(restTemplate.exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenThrow(new ResourceAccessException("https://example.com?secret=xoxb-123"));

        TaskExecutionResult result = executor.execute(task, execution, context);
        assertThat(result.getStatus()).isEqualTo(TaskExecutionResult.Status.FAILED);
        assertThat(result.getErrorMessage()).isEqualTo("Connector request failed: transport error");
    }


    @Test
    void execute_credentialInJsonFieldFailsWithoutPartialWorkflowResult() throws Exception {
        manifest.setAuthType(ConnectorAuthType.API_KEY);
        manifest.setAuthHeaderName("X-Vendor-Access");
        credential.setCredentials(Map.of("apiKey", "synthetic-vendor-key"));
        when(connectorRegistry.findById("slack")).thenReturn(Optional.of(manifest));
        when(credentialProvider.resolveCredential(eq("cred-1"), eq("slack"), any())).thenReturn(Optional.of(credential));
        when(variableResolver.resolveValue(any(), any(ExecutionContext.class))).thenAnswer(inv -> inv.getArgument(0));
        when(restTemplate.exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{\"field\":true}"));
        when(objectMapper.readValue(eq("{\"field\":true}"), any(TypeReference.class)))
                .thenReturn(Map.of("synthetic-vendor-key", "first", "ordinary", "second"));

        TaskExecutionResult result = executor.execute(task, execution, context);
        assertThat(result.getStatus()).isEqualTo(TaskExecutionResult.Status.FAILED);
        assertThat(result.getErrorMessage()).isEqualTo("Response withheld to protect credential material");
        assertThat(((ConnectorTaskExecutionData) result.getExecutionData()).getResponse().getBody()).isNull();
        assertThat(result.getOutput()).isEmpty();
    }


    @Test
    void execute_oauthPublicClientIdRemainsUsableWhileActualSecretsAreMasked() throws Exception {
        manifest.setAuthType(ConnectorAuthType.OAUTH2);
        credential.setCredentials(Map.of("access_token", "synthetic-access-token", "refresh_token", "synthetic-refresh-token",
                "client_secret", "synthetic-client-secret", "client_id", "public-client-id"));
        when(connectorRegistry.findById("slack")).thenReturn(Optional.of(manifest));
        when(credentialProvider.resolveCredential(eq("cred-1"), eq("slack"), any())).thenReturn(Optional.of(credential));
        when(variableResolver.resolveValue(any(), any(ExecutionContext.class))).thenAnswer(inv -> inv.getArgument(0));
        when(restTemplate.exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{\"echo\":true}"));
        when(objectMapper.readValue(eq("{\"echo\":true}"), any(TypeReference.class)))
                .thenReturn(Map.of("clientId", "public-client-id", "echo", List.of(
                        "synthetic-access-token", "synthetic-refresh-token", "synthetic-client-secret")));

        TaskExecutionResult result = executor.execute(task, execution, context);
        ArgumentCaptor<HttpEntity> request = ArgumentCaptor.forClass(HttpEntity.class);
        verify(restTemplate).exchange(anyString(), eq(HttpMethod.POST), request.capture(), eq(String.class));
        assertThat(request.getValue().getHeaders().getFirst("Authorization")).isEqualTo("Bearer synthetic-access-token");
        assertThat(result.getStatus()).isEqualTo(TaskExecutionResult.Status.COMPLETED);
        assertThat(result.getOutput().get("body")).isEqualTo(Map.of("clientId", "public-client-id", "echo",
                List.of("[REDACTED]", "[REDACTED]", "[REDACTED]")));
    }

}
