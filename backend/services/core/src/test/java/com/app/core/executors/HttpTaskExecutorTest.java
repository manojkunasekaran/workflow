package com.app.core.executors;

import com.app.common.entity.IntegrationCredential;
import com.app.common.entity.WorkflowExecution;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.task.execution.TaskExecutionResult;
import com.app.common.model.task.execution.HttpTaskExecutionData;
import com.app.common.model.task.parameters.HttpTaskParameters;
import com.app.core.model.ExecutionContext;
import com.app.core.service.CredentialProvider;
import com.app.core.service.VariableResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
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
import org.springframework.web.client.RestTemplate;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

// Should read the rules before creating/updating the test files
@ExtendWith(MockitoExtension.class)
public class HttpTaskExecutorTest {

    @Mock
    private RestTemplate restTemplate;

    @Mock
    private CredentialProvider credentialProvider;

    @Mock
    private VariableResolver variableResolver;

    @Mock
    private ObjectMapper objectMapper;

    @InjectMocks
    private HttpTaskExecutor executor;

    private WorkflowTask task;
    private HttpTaskParameters params;
    private ExecutionContext context;
    private WorkflowExecution execution;

    @BeforeEach
    void setUp() {
        params = new HttpTaskParameters();
        params.setUrl("https://api.example.com");
        params.setMethod("GET");

        task = new WorkflowTask();
        task.setTaskId("task1");
        task.setParameters(params);

        context = ExecutionContext.builder().build();
        execution = new WorkflowExecution();

        when(variableResolver.resolveString(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void execute_withBearerToken_shouldInjectAuthorizationHeader() {
        params.setCredentialId("cred-bearer");

        IntegrationCredential cred = new IntegrationCredential();
        cred.setType("BEARER_TOKEN");
        Map<String, String> secrets = new HashMap<>();
        secrets.put("token", "secret-token");
        cred.setCredentials(secrets);

        when(credentialProvider.resolveCredential(eq("cred-bearer"), any(), any())).thenReturn(Optional.of(cred));
        when(restTemplate.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{}"));

        TaskExecutionResult result = executor.execute(task, execution, context);

        assertEquals(TaskExecutionResult.Status.COMPLETED, result.getStatus());

        ArgumentCaptor<HttpEntity> entityCaptor = ArgumentCaptor.forClass(HttpEntity.class);
        verify(restTemplate).exchange(eq("https://api.example.com"), eq(HttpMethod.GET), entityCaptor.capture(), eq(String.class));

        HttpEntity entity = entityCaptor.getValue();
        HttpHeaders headers = entity.getHeaders();
        assertTrue(headers.containsKey(HttpHeaders.AUTHORIZATION));
        assertEquals("Bearer secret-token", headers.getFirst(HttpHeaders.AUTHORIZATION));
    }

    @Test
    void execute_withBasicAuth_shouldInjectAuthorizationHeader() throws Exception {
        params.setCredentialId("cred-basic");

        IntegrationCredential cred = new IntegrationCredential();
        cred.setType("BASIC_AUTH");
        Map<String, String> secrets = new HashMap<>();
        secrets.put("username", "admin");
        secrets.put("password", "pass");
        cred.setCredentials(secrets);

        when(credentialProvider.resolveCredential(eq("cred-basic"), any(), any())).thenReturn(Optional.of(cred));
        when(restTemplate.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{\"account\":true}"));
        when(objectMapper.readValue(eq("{\"account\":true}"), any(TypeReference.class)))
                .thenReturn(Map.of("adminId", "admin", "role", "administrator", "echo", "pass YWRtaW46cGFzcw=="));

        TaskExecutionResult result = executor.execute(task, execution, context);
        assertThat(result.getStatus()).isEqualTo(TaskExecutionResult.Status.COMPLETED);
        assertThat(result.getOutput().get("body")).isEqualTo(Map.of(
                "adminId", "admin", "role", "administrator", "echo", "[REDACTED] [REDACTED]"));

        ArgumentCaptor<HttpEntity> entityCaptor = ArgumentCaptor.forClass(HttpEntity.class);
        verify(restTemplate).exchange(anyString(), any(HttpMethod.class), entityCaptor.capture(), eq(String.class));

        HttpEntity entity = entityCaptor.getValue();
        HttpHeaders headers = entity.getHeaders();
        assertTrue(headers.containsKey(HttpHeaders.AUTHORIZATION));
        // Base64 of "admin:pass" is "YWRtaW46cGFzcw=="
        assertEquals("Basic YWRtaW46cGFzcw==", headers.getFirst(HttpHeaders.AUTHORIZATION));
    }

    @Test
    void execute_persistsSafeMetadataAndKeepsActualCustomCredentialRequestUnchanged() {
        String url = "https://user:url-password@api.example.com/private-path?token=query-secret#hidden";
        params.setUrl(url);
        params.setMethod("POST");
        params.setBody("request-body-secret");
        params.setCredentialId("cred-custom");
        params.setHeaders(Map.of("Authorization", "Bearer manual-token", "Cookie", "session=manual-cookie",
                "Proxy-Authorization", "Basic proxy-secret", "Accept", "application/json", "X-Unclassified", "private"));
        IntegrationCredential cred = new IntegrationCredential();
        cred.setType("CUSTOM_HEADER");
        cred.setCredentials(Map.of("X-Tenant-Access", "known-credential", "Content-Type", "configured-secret"));
        when(credentialProvider.resolveCredential(eq("cred-custom"), any(), any())).thenReturn(Optional.of(cred));

        HttpHeaders responseHeaders = new HttpHeaders();
        responseHeaders.add("Set-Cookie", "session=response-cookie; HttpOnly");
        responseHeaders.add("x-tenant-access", "known-credential");
        responseHeaders.add("x-api-key", "response-key");
        responseHeaders.add("Link", "next-page");
        responseHeaders.add("X-Next-Page-Token", "opaque-page-cursor");
        responseHeaders.add("X-Echo", "known-credential");
        responseHeaders.add("Content-Length", "10");
        String responseBody = "visible known-credential manual-token manual-cookie proxy-secret response-cookie response-key configured-secret url-password query-secret";
        when(restTemplate.exchange(eq(url), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenReturn(new ResponseEntity<>(responseBody, responseHeaders, HttpStatus.OK));

        TaskExecutionResult result = executor.execute(task, execution, context);
        ArgumentCaptor<HttpEntity> entity = ArgumentCaptor.forClass(HttpEntity.class);
        verify(restTemplate).exchange(eq(url), eq(HttpMethod.POST), entity.capture(), eq(String.class));
        assertThat(entity.getValue().getBody()).isEqualTo("request-body-secret");
        assertThat(entity.getValue().getHeaders().getFirst("X-Tenant-Access")).isEqualTo("known-credential");
        assertThat(entity.getValue().getHeaders().getFirst("Authorization")).isEqualTo("Bearer manual-token");
        assertThat(entity.getValue().getHeaders().getFirst("Content-Type")).isEqualTo("configured-secret");

        HttpTaskExecutionData data = (HttpTaskExecutionData) result.getExecutionData();
        assertThat(data.getRequest().getUrl()).isEqualTo("https://api.example.com");
        assertThat(data.getRequest().getBody()).isNull();
        assertThat(data.getRequest().getHeaders()).containsExactlyEntriesOf(Map.of("Accept", "application/json"));
        assertThat(data.getResponse().getHeaders()).containsExactlyEntriesOf(Map.of("Content-Length", "10"));
        assertThat(data.getResponse().getBody().toString()).startsWith("visible ")
                .doesNotContain("known-credential", "manual-token", "manual-cookie", "proxy-secret", "response-cookie",
                        "response-key", "configured-secret", "url-password", "query-secret");
        @SuppressWarnings("unchecked") Map<String, String> outputHeaders = (Map<String, String>) result.getOutput().get("headers");
        assertThat(outputHeaders).containsEntry("Link", "next-page")
                .containsEntry("X-Next-Page-Token", "opaque-page-cursor")
                .containsEntry("X-Echo", "[REDACTED]")
                .doesNotContainKeys("Set-Cookie", "x-tenant-access", "x-api-key");
        assertThat(result.getOutput().get("body")).isEqualTo(data.getResponse().getBody());
    }

    @Test
    void execute_errorResponseAndTransportFailureDoNotPersistCredentialText() {
        params.setHeaders(Map.of("Authorization", "Bearer known-token"));
        HttpHeaders responseHeaders = new HttpHeaders();
        responseHeaders.add("Set-Cookie", "session=error-cookie; HttpOnly");
        HttpClientErrorException error = HttpClientErrorException.create(HttpStatus.BAD_REQUEST, "Bad Request",
                responseHeaders, "known-token error-cookie".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
        when(restTemplate.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), eq(String.class)))
                .thenThrow(error)
                .thenThrow(new ResourceAccessException("https://user:known-token@example.com?secret=value"));

        TaskExecutionResult failed = executor.execute(task, execution, context);
        assertThat(failed.getStatus()).isEqualTo(TaskExecutionResult.Status.FAILED);
        assertThat(failed.getExecutionData().toString()).doesNotContain("known-token", "error-cookie");
        assertThat(failed.getOutput().toString()).doesNotContain("known-token", "error-cookie");
        assertThat(failed.getErrorMessage()).contains("400").doesNotContain("known-token", "error-cookie");
        TaskExecutionResult transport = executor.execute(task, execution, context);
        assertThat(transport.getStatus()).isEqualTo(TaskExecutionResult.Status.FAILED);
        assertThat(transport.getErrorMessage()).isEqualTo("HTTP request failed: transport error");
    }


    @Test
    void execute_ambiguousShortCredentialEchoFailsWithoutPersistingResponse() {
        params.setHeaders(Map.of("Authorization", "Bearer x"));
        when(restTemplate.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok("ordinary text"));

        TaskExecutionResult result = executor.execute(task, execution, context);
        HttpTaskExecutionData data = (HttpTaskExecutionData) result.getExecutionData();
        assertThat(result.getStatus()).isEqualTo(TaskExecutionResult.Status.FAILED);
        assertThat(result.getErrorMessage()).isEqualTo("Response withheld to protect credential material");
        assertThat(data.getResponse().getBody()).isNull();
        assertThat(data.getResponse().getStatusCode()).isEqualTo(200);
        assertThat(result.getOutput()).isEmpty();
    }

}
