package com.app.core.executors;

import com.app.common.entity.WorkflowExecution;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.task.execution.TaskExecutionResult;
import com.app.common.model.task.execution.HttpTaskExecutionData;
import com.app.common.model.task.parameters.HttpTaskParameters;
import com.app.core.model.ExecutionContext;
import com.app.core.service.VariableResolver;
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
import org.springframework.web.client.RestTemplate;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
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

        lenient().when(variableResolver.resolveString(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void explicitlySelectedStoredSecretIsNeverResolvedOrSentToAGenericUrl() {
        params.setUrl("http://127.0.0.1:1/synthetic");
        for (String reference : java.util.List.of("saved", "{{reference}}", " ")) {
            params.setCredentialId(reference);
            TaskExecutionResult result = executor.execute(task, execution, context);
            assertThat(result.getStatus()).isEqualTo(TaskExecutionResult.Status.FAILED);
            assertThat(result.getErrorMessage()).isEqualTo("Saved credentials require a destination-bound connector");
            assertThat(result.getExecutionData()).isNull();
        }
        verifyNoInteractions(restTemplate, variableResolver, objectMapper);
    }

    @Test
    void requestOwnedAuthorizationStillWorksWithoutAStoredReference() {
        params.setHeaders(Map.of("Authorization", "Basic YWRtaW46cGFzcw=="));
        when(restTemplate.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok("ok"));
        TaskExecutionResult result = executor.execute(task, execution, context);
        assertThat(result.getStatus()).isEqualTo(TaskExecutionResult.Status.COMPLETED);
        ArgumentCaptor<HttpEntity> sent = ArgumentCaptor.forClass(HttpEntity.class);
        verify(restTemplate).exchange(anyString(), eq(HttpMethod.GET), sent.capture(), eq(String.class));
        assertThat(sent.getValue().getHeaders().getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo("Basic YWRtaW46cGFzcw==");
        assertThat(result.getExecutionData().toString()).doesNotContain("YWRtaW46cGFzcw==");
    }

    @Test
    void execute_persistsSafeMetadataAndKeepsExplicitHeaderRequestUnchanged() {
        String url = "https://user:url-password@api.example.com/private-path?token=query-secret#hidden";
        params.setUrl(url);
        params.setMethod("POST");
        params.setBody("request-body-secret");
        params.setHeaders(Map.of("Authorization", "Bearer manual-token", "Cookie", "session=manual-cookie",
                "Proxy-Authorization", "Basic proxy-secret", "Accept", "application/json", "X-Unclassified", "private"));

        HttpHeaders responseHeaders = new HttpHeaders();
        responseHeaders.add("Set-Cookie", "session=response-cookie; HttpOnly");
        responseHeaders.add("x-api-key", "response-key");
        responseHeaders.add("Link", "next-page");
        responseHeaders.add("X-Next-Page-Token", "opaque-page-cursor");
        responseHeaders.add("X-Echo", "manual-token");
        responseHeaders.add("Content-Length", "10");
        String responseBody = "visible manual-token manual-cookie proxy-secret response-cookie response-key url-password query-secret";
        when(restTemplate.exchange(eq(url), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenReturn(new ResponseEntity<>(responseBody, responseHeaders, HttpStatus.OK));

        TaskExecutionResult result = executor.execute(task, execution, context);
        ArgumentCaptor<HttpEntity> entity = ArgumentCaptor.forClass(HttpEntity.class);
        verify(restTemplate).exchange(eq(url), eq(HttpMethod.POST), entity.capture(), eq(String.class));
        assertThat(entity.getValue().getBody()).isEqualTo("request-body-secret");
        assertThat(entity.getValue().getHeaders().getFirst("Authorization")).isEqualTo("Bearer manual-token");

        HttpTaskExecutionData data = (HttpTaskExecutionData) result.getExecutionData();
        assertThat(data.getRequest().getUrl()).isEqualTo("https://api.example.com");
        assertThat(data.getRequest().getBody()).isNull();
        assertThat(data.getRequest().getHeaders()).containsExactlyEntriesOf(Map.of("Accept", "application/json"));
        assertThat(data.getResponse().getHeaders()).containsExactlyEntriesOf(Map.of("Content-Length", "10"));
        assertThat(data.getResponse().getBody().toString()).startsWith("visible ")
                .doesNotContain("manual-token", "manual-cookie", "proxy-secret", "response-cookie",
                        "response-key", "url-password", "query-secret");
        @SuppressWarnings("unchecked") Map<String, String> outputHeaders = (Map<String, String>) result.getOutput().get("headers");
        assertThat(outputHeaders).containsEntry("Link", "next-page")
                .containsEntry("X-Next-Page-Token", "opaque-page-cursor")
                .containsEntry("X-Echo", "[REDACTED]")
                .doesNotContainKeys("Set-Cookie", "x-api-key");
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
