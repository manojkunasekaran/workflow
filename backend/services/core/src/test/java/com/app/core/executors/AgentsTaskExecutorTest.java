package com.app.core.executors;

import com.app.common.entity.IntegrationCredential;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowExecution;
import com.app.common.model.mcp.McpToolDescriptor;
import com.app.common.model.task.TaskType;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.task.execution.AgentsTaskExecutionData;
import com.app.common.model.task.execution.TaskExecutionResult;
import com.app.common.model.task.parameters.AgentsTaskParameters;
import com.app.common.model.task.parameters.HttpTaskParameters;
import com.app.core.executors.llm.LlmProviderAdapter;
import com.app.core.model.ExecutionContext;
import com.app.core.service.CredentialProvider;
import com.app.core.service.VariableResolver;
import com.app.core.service.WorkflowEngine;
import com.app.execution.events.ExecutionEventPublisher;
import com.app.capability.mcp.api.McpToolDiscoveryService;
import com.app.capability.mcp.api.McpToolInvoker;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.lang.reflect.Method;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AgentsTaskExecutorTest {

    @Mock
    private CredentialProvider credentialProvider;
    @Mock
    private VariableResolver variableResolver;
    @Mock
    private ExecutionEventPublisher eventPublisher;
    @Mock
    private List<LlmProviderAdapter> adapters;
    @Mock
    private McpToolDiscoveryService mcpToolDiscoveryService;
    @Mock
    private McpToolInvoker mcpToolInvoker;
    @Mock
    private WorkflowEngine workflowEngine;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private AgentsTaskExecutor executor;

    @BeforeEach
    void setUp() throws Exception {
        executor = new AgentsTaskExecutor(
                credentialProvider,
                variableResolver,
                objectMapper,
                eventPublisher,
                adapters,
                mcpToolDiscoveryService,
                mcpToolInvoker);
        var workflowEngineField = AgentsTaskExecutor.class.getDeclaredField("workflowEngine");
        workflowEngineField.setAccessible(true);
        workflowEngineField.set(executor, workflowEngine);
    }

    @Test
    void canExecute_onlyAgentsTask() {
        assertThat(executor.canExecute(TaskType.AGENTS_TASK)).isTrue();
        assertThat(executor.canExecute(TaskType.HTTP_TASK)).isFalse();
    }

    @Test
    void execute_rejectsInvalidParameters() {
        WorkflowTask task = new WorkflowTask();
        task.setTaskId("agent-1");
        task.setType(TaskType.AGENTS_TASK);
        task.setParameters(new HttpTaskParameters());

        assertThatThrownBy(() -> executor.execute(task, new WorkflowExecution(), context()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid parameters");
    }

    @Test
    void providerHttpClientNeverFollowsRedirects() throws Exception {
        var field = AgentsTaskExecutor.class.getDeclaredField("httpClient");
        field.setAccessible(true);
        var client = (java.net.http.HttpClient) field.get(executor);
        assertThat(client.followRedirects()).isEqualTo(java.net.http.HttpClient.Redirect.NEVER);
    }

    @Test
    void execute_missingCredentialFailsBeforeAdapterOrTools() {
        WorkflowTask task = new WorkflowTask();
        task.setTaskId("agent-1");
        task.setType(TaskType.AGENTS_TASK);
        task.setParameters(new AgentsTaskParameters());
        assertThat(executor.execute(task, new WorkflowExecution(), authorizedContext()).getStatus())
                .isEqualTo(TaskExecutionResult.Status.FAILED);
        verify(adapters, never()).stream();
        verify(mcpToolDiscoveryService, never()).listTools(any(), anyMap());
    }

    @Test
    void execute_rejectsUntrustedProviderOverrideBeforeAdapterOrTools() {
        ExecutionContext ctx = ExecutionContext.builder().organizationId("org").userId("actor").build();
        IntegrationCredential credential = new IntegrationCredential();
        credential.setOrganizationId("org");
        credential.setUserId("actor");
        credential.setConnectorId("openai");
        credential.setCredentials(Map.of("apiKey", "synthetic-token"));
        AgentsTaskParameters params = new AgentsTaskParameters();
        params.setCredentialId("cred");
        params.setProviderUrl("https://evil.example");
        when(variableResolver.resolveString("cred", ctx)).thenReturn("cred");
        when(variableResolver.resolveString("https://evil.example", ctx)).thenReturn("https://evil.example");
        when(credentialProvider.resolveCredential("cred", null, ctx)).thenReturn(Optional.of(credential));
        WorkflowTask task = new WorkflowTask();
        task.setTaskId("agent-1");
        task.setType(TaskType.AGENTS_TASK);
        task.setParameters(params);
        assertThat(executor.execute(task, new WorkflowExecution(), ctx).getStatus())
                .isEqualTo(TaskExecutionResult.Status.FAILED);
        verify(adapters, never()).stream();
        verify(mcpToolDiscoveryService, never()).listTools(any(), anyMap());
    }

    private WorkflowTask aiTask(boolean streaming) {
        AgentsTaskParameters params = new AgentsTaskParameters();
        params.setCredentialId("cred");
        params.setStream(streaming);
        WorkflowTask task = new WorkflowTask();
        task.setTaskId("agent-1");
        task.setType(TaskType.AGENTS_TASK);
        task.setParameters(params);
        return task;
    }

    private ExecutionContext authorizedContext() {
        return ExecutionContext.builder().organizationId("org").userId("actor").build();
    }

    private void stubOwnedCredential(ExecutionContext ctx) {
        IntegrationCredential credential = new IntegrationCredential();
        credential.setOrganizationId("org");
        credential.setUserId("actor");
        credential.setConnectorId("openai");
        credential.setCredentials(Map.of("apiKey", "synthetic-token"));
        when(variableResolver.resolveString("cred", ctx)).thenReturn("cred");
        when(credentialProvider.resolveCredential("cred", null, ctx)).thenReturn(Optional.of(credential));
    }

    private AgentsTaskExecutor withTransport(java.net.http.HttpClient client, LlmProviderAdapter adapter) {
        return new AgentsTaskExecutor(credentialProvider, variableResolver, objectMapper, eventPublisher,
                List.of(adapter), mcpToolDiscoveryService, mcpToolInvoker, client);
    }


    private static InputStream body(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    private static InputStream trackedBody(String text, AtomicBoolean closed) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)) {
            @Override public void close() { closed.set(true); }
        };
    }

    private static void setLimit(AgentsTaskExecutor target, String field, int value) throws Exception {
        var property = AgentsTaskExecutor.class.getDeclaredField(field);
        property.setAccessible(true);
        property.setInt(target, value);
    }

    @Test
    void invalidProviderDeadlineDeniesBeforeCredentialResolution() throws Exception {
        setLimit(executor, "providerTurnTimeoutSeconds", 301);
        assertThat(executor.execute(aiTask(false), new WorkflowExecution(), authorizedContext()).getStatus())
                .isEqualTo(TaskExecutionResult.Status.FAILED);
        verifyNoInteractions(credentialProvider, variableResolver, adapters, eventPublisher, mcpToolInvoker);
    }

    @Test
    void responseHeaderDeadlineCancelsPendingRequestWithoutParsingOrTools() throws Exception {
        var ctx = authorizedContext();
        stubOwnedCredential(ctx);
        var client = mock(java.net.http.HttpClient.class);
        var adapter = spy(new com.app.core.executors.llm.OpenAiProviderAdapter(objectMapper));
        var pending = new CompletableFuture<java.net.http.HttpResponse<InputStream>>();
        when(client.<InputStream>sendAsync(any(), any())).thenReturn(pending);
        var bounded = withTransport(client, adapter);
        setLimit(bounded, "providerTurnTimeoutSeconds", 1);

        var result = bounded.execute(aiTask(false), new WorkflowExecution(), ctx);

        assertThat(result.getStatus()).isEqualTo(TaskExecutionResult.Status.FAILED);
        assertThat(result.getErrorMessage()).isEqualTo("AGENTS request failed");
        assertThat(pending.isCancelled()).isTrue();
        verify(adapter, never()).parseResponse(any());
        verifyNoInteractions(eventPublisher, mcpToolInvoker);
    }

    @Test
    void stalledBodyCancelsPublisherAndNeverParsesOrInvokesTools() throws Exception {
        var ctx = authorizedContext();
        stubOwnedCredential(ctx);
        var client = mock(java.net.http.HttpClient.class);
        var adapter = spy(new com.app.core.executors.llm.OpenAiProviderAdapter(objectMapper));
        var subscription = mock(Flow.Subscription.class);
        @SuppressWarnings("unchecked")
        java.net.http.HttpResponse<InputStream> response = mock(java.net.http.HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(client.<InputStream>sendAsync(any(), any())).thenAnswer(invocation -> {
            java.net.http.HttpResponse.BodyHandler<InputStream> handler = invocation.getArgument(1);
            var subscriber = handler.apply(mock(java.net.http.HttpResponse.ResponseInfo.class));
            subscriber.onSubscribe(subscription);
            when(response.body()).thenReturn(subscriber.getBody().toCompletableFuture().join());
            return CompletableFuture.completedFuture(response);
        });
        var bounded = withTransport(client, adapter);
        setLimit(bounded, "providerTurnTimeoutSeconds", 4);
        setLimit(bounded, "providerBodyIdleTimeoutSeconds", 1);

        var result = bounded.execute(aiTask(true), new WorkflowExecution(), ctx);

        assertThat(result.getStatus()).isEqualTo(TaskExecutionResult.Status.FAILED);
        assertThat(result.getErrorMessage()).isEqualTo("AGENTS request failed");
        verify(subscription).request(1);
        verify(subscription).cancel();
        verify(adapter, never()).parseStreamChunk(any());
        verifyNoInteractions(eventPublisher, mcpToolInvoker);
    }

    @Test
    void oversizedSseLineNeverReachesProviderParserAndClosesBody() throws Exception {
        var ctx = authorizedContext();
        stubOwnedCredential(ctx);
        var client = mock(java.net.http.HttpClient.class);
        var adapter = spy(new com.app.core.executors.llm.OpenAiProviderAdapter(objectMapper));
        @SuppressWarnings("unchecked")
        java.net.http.HttpResponse<InputStream> response = mock(java.net.http.HttpResponse.class);
        var closed = new AtomicBoolean();
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn(trackedBody("x".repeat(65), closed));
        when(client.<InputStream>sendAsync(any(), any())).thenReturn(CompletableFuture.completedFuture(response));
        var bounded = withTransport(client, adapter);
        setLimit(bounded, "maxSseLineBytes", 64);
        assertThat(bounded.execute(aiTask(true), new WorkflowExecution(), ctx).getStatus())
                .isEqualTo(TaskExecutionResult.Status.FAILED);
        assertThat(closed.get()).isTrue();
        verify(adapter, never()).parseStreamChunk(any());
        verifyNoInteractions(eventPublisher, mcpToolInvoker);
    }

    @Test
    void oversizedNonStreamingBodyNeverReachesParserAndClosesBody() throws Exception {
        var ctx = authorizedContext();
        stubOwnedCredential(ctx);
        var client = mock(java.net.http.HttpClient.class);
        var adapter = spy(new com.app.core.executors.llm.OpenAiProviderAdapter(objectMapper));
        @SuppressWarnings("unchecked")
        java.net.http.HttpResponse<InputStream> response = mock(java.net.http.HttpResponse.class);
        var closed = new AtomicBoolean();
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn(trackedBody("private-synthetic".repeat(10), closed));
        when(client.<InputStream>sendAsync(any(), any())).thenReturn(CompletableFuture.completedFuture(response));
        var bounded = withTransport(client, adapter);
        setLimit(bounded, "maxResponseBytesPerTurn", 64);
        var result = bounded.execute(aiTask(false), new WorkflowExecution(), ctx);
        assertThat(result.getStatus()).isEqualTo(TaskExecutionResult.Status.FAILED);
        assertThat(result.getErrorMessage()).isEqualTo("AGENTS request failed");
        assertThat(closed.get()).isTrue();
        verify(adapter, never()).parseResponse(any());
    }

    @Test
    void streamingDecodedByteLimitCountsUtf8AcrossChunksBeforePublishing() throws Exception {
        var ctx = authorizedContext();
        stubOwnedCredential(ctx);
        var client = mock(java.net.http.HttpClient.class);
        var adapter = spy(new com.app.core.executors.llm.OpenAiProviderAdapter(objectMapper));
        @SuppressWarnings("unchecked")
        java.net.http.HttpResponse<InputStream> response = mock(java.net.http.HttpResponse.class);
        var closed = new AtomicBoolean();
        String chunk = "data: {\"choices\":[{\"delta\":{\"content\":\"éééé\"}}]}";
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn(trackedBody(chunk + "\r\n" + chunk, closed));
        when(client.<InputStream>sendAsync(any(), any())).thenReturn(CompletableFuture.completedFuture(response));
        var bounded = withTransport(client, adapter);
        setLimit(bounded, "maxDecodedBytesPerTurn", 15);
        var result = bounded.execute(aiTask(true), new WorkflowExecution(), ctx);
        assertThat(result.getStatus()).isEqualTo(TaskExecutionResult.Status.FAILED);
        assertThat(closed.get()).isTrue();
        verify(eventPublisher, org.mockito.Mockito.times(1)).publish(any());
        verifyNoInteractions(mcpToolInvoker);
    }

    @Test
    void fragmentedToolArgumentsCannotExceedCumulativeDecodedBudget() throws Exception {
        var ctx = authorizedContext();
        stubOwnedCredential(ctx);
        var client = mock(java.net.http.HttpClient.class);
        var adapter = spy(new com.app.core.executors.llm.OpenAiProviderAdapter(objectMapper));
        @SuppressWarnings("unchecked")
        java.net.http.HttpResponse<InputStream> response = mock(java.net.http.HttpResponse.class);
        var closed = new AtomicBoolean();
        String delta = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"" + "x".repeat(40) + "\"}}]}}]}";
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn(trackedBody(delta + "\n" + delta, closed));
        when(client.<InputStream>sendAsync(any(), any())).thenReturn(CompletableFuture.completedFuture(response));
        var bounded = withTransport(client, adapter);
        setLimit(bounded, "maxDecodedBytesPerTurn", 79);
        assertThat(bounded.execute(aiTask(true), new WorkflowExecution(), ctx).getStatus())
                .isEqualTo(TaskExecutionResult.Status.FAILED);
        assertThat(closed.get()).isTrue();
        verifyNoInteractions(mcpToolInvoker);
    }

    @Test
    void nonStreamingDecodedTextIsBoundedEvenWhenProviderIgnoresMaxTokens() throws Exception {
        var ctx = authorizedContext();
        stubOwnedCredential(ctx);
        var client = mock(java.net.http.HttpClient.class);
        var adapter = spy(new com.app.core.executors.llm.OpenAiProviderAdapter(objectMapper));
        @SuppressWarnings("unchecked")
        java.net.http.HttpResponse<InputStream> response = mock(java.net.http.HttpResponse.class);
        var closed = new AtomicBoolean();
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn(trackedBody("{\"choices\":[{\"message\":{\"content\":\"éééé\"}}]}", closed));
        when(client.<InputStream>sendAsync(any(), any())).thenReturn(CompletableFuture.completedFuture(response));
        var bounded = withTransport(client, adapter);
        setLimit(bounded, "maxDecodedBytesPerTurn", 7);
        var result = bounded.execute(aiTask(false), new WorkflowExecution(), ctx);
        assertThat(result.getStatus()).isEqualTo(TaskExecutionResult.Status.FAILED);
        assertThat(closed.get()).isTrue();
        verifyNoInteractions(mcpToolInvoker, eventPublisher);
    }

    @Test
    void invalidContextFailsBeforeCredentialResolution() {
        assertThat(executor.execute(aiTask(false), new WorkflowExecution(), null).getStatus())
                .isEqualTo(TaskExecutionResult.Status.FAILED);
        verifyNoInteractions(credentialProvider, variableResolver, adapters, mcpToolDiscoveryService);
    }

    @Test
    void credentialResolutionFailureReturnsGenericErrorBeforeProviderAccess() {
        var ctx = authorizedContext();
        when(variableResolver.resolveString("cred", ctx)).thenReturn("cred");
        when(credentialProvider.resolveCredential("cred", null, ctx))
                .thenThrow(new RuntimeException("synthetic-sensitive-cause"));
        var result = executor.execute(aiTask(false), new WorkflowExecution(), ctx);
        assertThat(result.getStatus()).isEqualTo(TaskExecutionResult.Status.FAILED);
        assertThat(result.getErrorMessage()).doesNotContain("synthetic-sensitive-cause");
        verifyNoInteractions(adapters, mcpToolDiscoveryService);
    }

    @Test
    void executorChecksFinalAdapterUriBeforeTransport() throws Exception {
        var ctx = authorizedContext();
        stubOwnedCredential(ctx);
        var client = mock(java.net.http.HttpClient.class);
        var adapter = mock(LlmProviderAdapter.class);
        when(adapter.supports(com.app.common.entity.LlmProviderType.OPENAI)).thenReturn(true);
        when(adapter.buildRequest(any())).thenReturn(java.net.http.HttpRequest
                .newBuilder(java.net.URI.create("https://attacker.example/test"))
                .header("Authorization", "Bearer synthetic-token").build());
        assertThat(withTransport(client, adapter).execute(aiTask(false), new WorkflowExecution(), ctx).getStatus())
                .isEqualTo(TaskExecutionResult.Status.FAILED);
        verifyNoInteractions(client);
        verify(adapter, never()).parseResponse(any());
    }

    @Test
    void authorizedExecutorBuildsCorrectProviderRequestAndParsesSuccessfulResponse() throws Exception {
        var ctx = authorizedContext();
        stubOwnedCredential(ctx);
        var client = mock(java.net.http.HttpClient.class);
        var adapter = spy(new com.app.core.executors.llm.OpenAiProviderAdapter(objectMapper));
        @SuppressWarnings("unchecked")
        java.net.http.HttpResponse<InputStream> response = mock(java.net.http.HttpResponse.class);
        when(client.<InputStream>sendAsync(any(), any())).thenReturn(CompletableFuture.completedFuture(response));
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenAnswer(ignored -> body("{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}"));
        assertThat(withTransport(client, adapter).execute(aiTask(false), new WorkflowExecution(), ctx).getStatus())
                .isEqualTo(TaskExecutionResult.Status.COMPLETED);
        ArgumentCaptor<java.net.http.HttpRequest> request = ArgumentCaptor.forClass(java.net.http.HttpRequest.class);
        verify(client).<InputStream>sendAsync(request.capture(), any());
        assertThat(request.getValue().uri().toString()).isEqualTo("https://api.openai.com/v1/chat/completions");
        assertThat(request.getValue().headers().firstValue("Authorization")).contains("Bearer synthetic-token");
        verify(adapter).parseResponse(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {302, 307, 401, 500})
    void unsuccessfulResponseIsNeverParsed(int status) throws Exception {
        var ctx = authorizedContext();
        stubOwnedCredential(ctx);
        var client = mock(java.net.http.HttpClient.class);
        var adapter = spy(new com.app.core.executors.llm.OpenAiProviderAdapter(objectMapper));
        @SuppressWarnings("unchecked")
        java.net.http.HttpResponse<InputStream> response = mock(java.net.http.HttpResponse.class);
        when(client.<InputStream>sendAsync(any(), any())).thenReturn(CompletableFuture.completedFuture(response));
        when(response.statusCode()).thenReturn(status);
        var closed = new AtomicBoolean();
        when(response.body()).thenReturn(trackedBody("ignored", closed));
        assertThat(withTransport(client, adapter).execute(aiTask(false), new WorkflowExecution(), ctx).getStatus())
                .isEqualTo(TaskExecutionResult.Status.FAILED);
        verify(response).body();
        assertThat(closed.get()).isTrue();
        verify(adapter, never()).parseResponse(any());
        verify(client).<InputStream>sendAsync(any(), any());
    }

    @Test
    void streamingRedirectClosesBodyWithoutParsing() throws Exception {
        var ctx = authorizedContext();
        stubOwnedCredential(ctx);
        var client = mock(java.net.http.HttpClient.class);
        var adapter = spy(new com.app.core.executors.llm.OpenAiProviderAdapter(objectMapper));
        @SuppressWarnings("unchecked")
        java.net.http.HttpResponse<InputStream> response = mock(java.net.http.HttpResponse.class);
        var closed = new java.util.concurrent.atomic.AtomicBoolean();
        when(response.statusCode()).thenReturn(307);
        when(response.body()).thenReturn(trackedBody("data: synthetic", closed));
        when(client.<InputStream>sendAsync(any(), any())).thenReturn(CompletableFuture.completedFuture(response));
        assertThat(withTransport(client, adapter).execute(aiTask(true), new WorkflowExecution(), ctx).getStatus())
                .isEqualTo(TaskExecutionResult.Status.FAILED);
        assertThat(closed.get()).isTrue();
        verify(adapter, never()).parseStreamChunk(any());
        verify(client).<InputStream>sendAsync(any(), any());
    }


    @Test
    void overLimitParametersFailBeforeCredentialsToolsOrProvider() {
        var ctx = authorizedContext();
        for (var field : List.<java.util.function.Consumer<AgentsTaskParameters>>of(
                p -> p.setMaxLoops(21), p -> p.setMaxLoops(0),
                p -> p.setMaxTokens(8193), p -> p.setMaxTokens(0),
                p -> p.setMaxMcpToolCallsPerRun(51),
                p -> p.setMcpToolCallTimeoutSeconds(121))) {
            var task = aiTask(false);
            field.accept((AgentsTaskParameters) task.getParameters());
            var result = executor.execute(task, new WorkflowExecution(), ctx);
            assertThat(result.getStatus()).isEqualTo(TaskExecutionResult.Status.FAILED);
            assertThat(result.getErrorMessage()).contains("execution limits");
        }
        verifyNoInteractions(credentialProvider, variableResolver, adapters, mcpToolDiscoveryService);
    }

    @Test
    void configuredBoundaryPassesAndDefaultOutputTokensAreBounded() throws Exception {
        var ctx = authorizedContext();
        stubOwnedCredential(ctx);
        var client = mock(java.net.http.HttpClient.class);
        var adapter = spy(new com.app.core.executors.llm.OpenAiProviderAdapter(objectMapper));
        @SuppressWarnings("unchecked")
        java.net.http.HttpResponse<InputStream> response = mock(java.net.http.HttpResponse.class);
        when(client.<InputStream>sendAsync(any(), any())).thenReturn(CompletableFuture.completedFuture(response));
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenAnswer(ignored -> body("{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}"));
        var task = aiTask(false);
        var params = (AgentsTaskParameters) task.getParameters();
        params.setMaxLoops(20);
        params.setMaxTokens(8192);
        assertThat(withTransport(client, adapter).execute(task, new WorkflowExecution(), ctx).getStatus())
                .isEqualTo(TaskExecutionResult.Status.COMPLETED);
        params.setMaxTokens(null);
        assertThat(withTransport(client, adapter).execute(task, new WorkflowExecution(), ctx).getStatus())
                .isEqualTo(TaskExecutionResult.Status.COMPLETED);
        var captured = ArgumentCaptor.forClass(com.app.core.model.llm.LlmRequestContext.class);
        verify(adapter, org.mockito.Mockito.times(2)).buildRequest(captured.capture());
        assertThat(captured.getAllValues()).extracting(com.app.core.model.llm.LlmRequestContext::getMaxTokens)
                .containsExactly(8192, 1024);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {-1, 64, Integer.MAX_VALUE})
    void invalidStreamingToolIndexFailsAndClosesBody(int index) throws Exception {
        var ctx = authorizedContext();
        stubOwnedCredential(ctx);
        var client = mock(java.net.http.HttpClient.class);
        var adapter = spy(new com.app.core.executors.llm.OpenAiProviderAdapter(objectMapper));
        @SuppressWarnings("unchecked")
        java.net.http.HttpResponse<InputStream> response = mock(java.net.http.HttpResponse.class);
        var closed = new java.util.concurrent.atomic.AtomicBoolean();
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn(trackedBody("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":" + index + "}]}}]}", closed));
        when(client.<InputStream>sendAsync(any(), any())).thenReturn(CompletableFuture.completedFuture(response));
        assertThat(withTransport(client, adapter).execute(aiTask(true), new WorkflowExecution(), ctx).getStatus())
                .isEqualTo(TaskExecutionResult.Status.FAILED);
        assertThat(closed.get()).isTrue();
        verifyNoInteractions(mcpToolInvoker);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"success", "decoded-limit", "raw-limit"})
    void streamingUsageAndCumulativeBudgetsAcrossToolTurns(String scenario) throws Exception {
        var ctx = authorizedContext();
        stubOwnedCredential(ctx);
        var toolCredential = new IntegrationCredential();
        toolCredential.setName("Server");
        toolCredential.setCredentials(Map.of("token", "synthetic"));
        when(variableResolver.resolveString("tool-cred", ctx)).thenReturn("tool-cred");
        when(credentialProvider.resolveCredential("tool-cred", null, ctx)).thenReturn(Optional.of(toolCredential));
        when(mcpToolDiscoveryService.listTools(eq(toolCredential), anyMap())).thenReturn(List.of(
                new McpToolDescriptor("search", "Search docs", Map.of("type", "object"))));
        when(mcpToolInvoker.callTool(eq(toolCredential), anyMap(), eq("search"), anyMap(), eq(30)))
                .thenReturn(McpSchema.CallToolResult.builder().content(List.of(
                        McpSchema.TextContent.builder("found").build())).isError(false).build());
        var task = aiTask(true);
        ((AgentsTaskParameters) task.getParameters()).setTools(List.of(mcpTool("tool-cred", "search")));
        var client = mock(java.net.http.HttpClient.class);
        var adapter = new com.app.core.executors.llm.OpenAiProviderAdapter(objectMapper);
        @SuppressWarnings("unchecked")
        java.net.http.HttpResponse<InputStream> first = mock(java.net.http.HttpResponse.class);
        @SuppressWarnings("unchecked")
        java.net.http.HttpResponse<InputStream> second = mock(java.net.http.HttpResponse.class);
        when(first.statusCode()).thenReturn(200);
        when(second.statusCode()).thenReturn(200);
        String firstPayload = String.join("\n",
                "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call-1\",\"function\":{\"name\":\"server__search\",\"arguments\":\"{}\"}}]}}]}",
                "data: {\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2}}",
                "data: {\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":3}}");
        var firstClosed = new AtomicBoolean();
        var secondClosed = new AtomicBoolean();
        when(first.body()).thenReturn(trackedBody(firstPayload, firstClosed));
        when(second.body()).thenReturn(trackedBody(String.join("\n",
                "data: {\"choices\":[{\"delta\":{\"content\":\"done\"}}]}",
                "data: {\"usage\":{\"prompt_tokens\":15,\"completion_tokens\":4}}"), secondClosed));
        when(client.<InputStream>sendAsync(any(), any())).thenReturn(CompletableFuture.completedFuture(first), CompletableFuture.completedFuture(second));
        var bounded = withTransport(client, adapter);
        if (scenario.equals("decoded-limit")) setLimit(bounded, "maxDecodedBytesPerRun", 24);
        if (scenario.equals("raw-limit")) setLimit(bounded, "maxResponseBytesPerRun", firstPayload.getBytes(StandardCharsets.UTF_8).length + 10);
        var result = bounded.execute(task, new WorkflowExecution(), ctx);
        assertThat(firstClosed.get()).isTrue();
        assertThat(secondClosed.get()).isTrue();
        verify(mcpToolInvoker, org.mockito.Mockito.times(1)).callTool(eq(toolCredential), anyMap(), eq("search"), anyMap(), eq(30));
        if (scenario.equals("success")) {
            assertThat(result.getStatus()).isEqualTo(TaskExecutionResult.Status.COMPLETED);
            assertThat(result.getOutput()).containsEntry("promptTokens", 25).containsEntry("completionTokens", 7)
                    .containsEntry("totalTokens", 32);
        } else {
            assertThat(result.getStatus()).isEqualTo(TaskExecutionResult.Status.FAILED);
            verifyNoInteractions(eventPublisher);
        }
    }

    @Test
    void providerUsageOverflowFailsRatherThanPublishingWrappedTotals() throws Exception {
        var ctx = authorizedContext();
        stubOwnedCredential(ctx);
        var client = mock(java.net.http.HttpClient.class);
        var adapter = new com.app.core.executors.llm.OpenAiProviderAdapter(objectMapper);
        @SuppressWarnings("unchecked")
        java.net.http.HttpResponse<InputStream> response = mock(java.net.http.HttpResponse.class);
        when(client.<InputStream>sendAsync(any(), any())).thenReturn(CompletableFuture.completedFuture(response));
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenAnswer(ignored -> body("{\"usage\":{\"prompt_tokens\":2147483647,\"completion_tokens\":1}}"));
        assertThat(withTransport(client, adapter).execute(aiTask(false), new WorkflowExecution(), ctx).getStatus())
                .isEqualTo(TaskExecutionResult.Status.FAILED);
    }

    @Test
    void resolveLlmToolName_usesCredentialSlugForMcpTools() {
        AgentsTaskParameters.AgentTool tool = new AgentsTaskParameters.AgentTool();
        tool.setSourceType(AgentsTaskParameters.AgentToolSource.MCP);
        tool.setCredentialId("cred-1");
        tool.setRemoteToolName("search");

        assertThat(AgentsTaskParameters.resolveLlmToolName(tool, "My MCP Server"))
                .isEqualTo("my_mcp_server__search");
    }

    @Test
    void executeTools_invokesMcpToolAndReturnsJsonResult() throws Exception {
        ExecutionContext executionContext = context();
        IntegrationCredential credential = new IntegrationCredential();
        credential.setId("cred-1");
        credential.setName("Server");
        credential.setCredentials(Map.of("token", "secret"));

        when(variableResolver.resolveString("cred-1", executionContext)).thenReturn("cred-1");
        when(credentialProvider.resolveCredential("cred-1", null, executionContext)).thenReturn(Optional.of(credential));
        when(mcpToolDiscoveryService.listTools(eq(credential), anyMap())).thenReturn(List.of(
                new McpToolDescriptor("search", "Search docs", Map.of("type", "object"))));

        McpSchema.CallToolResult callResult = McpSchema.CallToolResult.builder()
                .content(List.of(McpSchema.TextContent.builder("found").build()))
                .isError(false)
                .build();
        when(mcpToolInvoker.callTool(eq(credential), anyMap(), eq("search"), anyMap(), eq(30)))
                .thenReturn(callResult);

        AgentsTaskParameters params = new AgentsTaskParameters();
        AgentsTaskParameters.AgentTool toolDef = mcpTool("cred-1", "search");
        params.setTools(List.of(toolDef));
        Object mcpContext = invokePrefetchMcpTools(params, executionContext);

        List<ObjectNode> messages = new ArrayList<>();
        ObjectNode toolCall = objectMapper.createObjectNode();
        toolCall.put("id", "call-1");
        ObjectNode function = toolCall.putObject("function");
        function.put("name", "server__search");
        function.put("arguments", "{\"query\":\"hello\"}");

        boolean executed = invokeExecuteTools(
                List.of(toolCall),
                List.of(toolDef),
                new WorkflowExecution(),
                executionContext,
                messages,
                mcpContext,
                new int[]{0});

        assertThat(executed).isTrue();
        assertThat(messages).hasSize(1);
        assertThat(messages.get(0).get("content").asText()).contains("found");

        ArgumentCaptor<Map<String, Object>> argsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(mcpToolInvoker).callTool(eq(credential), anyMap(), eq("search"), argsCaptor.capture(), eq(30));
        assertThat(argsCaptor.getValue()).containsEntry("query", "hello");
    }

    @Test
    void executeTools_blocksMcpCallsWhenMaxExceeded() throws Exception {
        ExecutionContext executionContext = context();
        IntegrationCredential credential = new IntegrationCredential();
        credential.setId("cred-1");
        credential.setName("Server");
        credential.setCredentials(Map.of("token", "secret"));

        when(variableResolver.resolveString("cred-1", executionContext)).thenReturn("cred-1");
        when(credentialProvider.resolveCredential("cred-1", null, executionContext)).thenReturn(Optional.of(credential));
        when(mcpToolDiscoveryService.listTools(eq(credential), anyMap())).thenReturn(List.of(
                new McpToolDescriptor("search", "Search docs", Map.of("type", "object"))));

        AgentsTaskParameters params = new AgentsTaskParameters();
        params.setMaxMcpToolCallsPerRun(0);
        AgentsTaskParameters.AgentTool toolDef = mcpTool("cred-1", "search");
        params.setTools(List.of(toolDef));
        Object mcpContext = invokePrefetchMcpTools(params, executionContext);

        List<ObjectNode> messages = new ArrayList<>();
        ObjectNode toolCall = objectMapper.createObjectNode();
        toolCall.put("id", "call-1");
        ObjectNode function = toolCall.putObject("function");
        function.put("name", "server__search");
        function.put("arguments", "{}");

        invokeExecuteTools(
                List.of(toolCall),
                List.of(toolDef),
                new WorkflowExecution(),
                executionContext,
                messages,
                mcpContext,
                new int[]{0});

        assertThat(messages.get(0).get("content").asText())
                .contains("Maximum MCP tool calls per run exceeded");
        verify(mcpToolInvoker, never()).callTool(any(), anyMap(), any(), anyMap(), anyInt());
    }

    @Test
    void agentsExecutionData_includesLoopExhaustionWarningInOutput() {
        AgentsTaskExecutionData data = AgentsTaskExecutionData.builder()
                .loopExhausted(true)
                .warning("Agent loop limit (10) reached while the model requested additional tool calls")
                .generatedText("partial answer")
                .build();

        assertThat(data.toOutputMap())
                .containsEntry("loopExhausted", true)
                .containsEntry("warning", data.getWarning())
                .containsEntry("generatedText", "partial answer");
    }

    @Test
    void executeTools_returnsFalseWhenNoToolsConfigured() throws Exception {
        ExecutionContext executionContext = context();
        List<ObjectNode> messages = new ArrayList<>();
        ObjectNode toolCall = objectMapper.createObjectNode();
        toolCall.put("id", "call-1");
        ObjectNode function = toolCall.putObject("function");
        function.put("name", "missing_tool");
        function.put("arguments", "{}");

        AgentsTaskParameters params = new AgentsTaskParameters();
        Object mcpContext = invokePrefetchMcpTools(params, executionContext);

        boolean executed = invokeExecuteTools(
                List.of(toolCall),
                List.of(),
                new WorkflowExecution(),
                executionContext,
                messages,
                mcpContext,
                new int[]{0});

        assertThat(executed).isFalse();
        assertThat(messages).isEmpty();
    }

    @Test
    void executeTools_invokesSubTaskForTaskTool() throws Exception {
        ExecutionContext executionContext = context();
        WorkflowTask httpTask = new WorkflowTask();
        httpTask.setTaskId("http_1");
        httpTask.setType(TaskType.HTTP_TASK);
        httpTask.setParameters(new HttpTaskParameters());
        executionContext.getWorkflowDefinition().setTasks(List.of(httpTask));

        AgentsTaskParameters.AgentTool toolDef = new AgentsTaskParameters.AgentTool();
        toolDef.setSourceType(AgentsTaskParameters.AgentToolSource.TASK);
        toolDef.setName("fetch");
        toolDef.setTargetTaskId("http_1");

        when(workflowEngine.executeSubTask(eq(httpTask), any(), eq(executionContext)))
                .thenReturn(TaskExecutionResult.builder()
                        .status(TaskExecutionResult.Status.COMPLETED)
                        .output(Map.of("status", 200))
                        .build());

        List<ObjectNode> messages = new ArrayList<>();
        ObjectNode toolCall = objectMapper.createObjectNode();
        toolCall.put("id", "call-2");
        ObjectNode function = toolCall.putObject("function");
        function.put("name", "fetch");
        function.put("arguments", "{\"url\":\"https://example.com\"}");

        AgentsTaskParameters params = new AgentsTaskParameters();
        Object mcpContext = invokePrefetchMcpTools(params, executionContext);

        boolean executed = invokeExecuteTools(
                List.of(toolCall),
                List.of(toolDef),
                new WorkflowExecution(),
                executionContext,
                messages,
                mcpContext,
                new int[]{0});

        assertThat(executed).isTrue();
        assertThat(messages.get(0).get("content").asText()).contains("200");
        verify(workflowEngine).executeSubTask(eq(httpTask), any(), eq(executionContext));
    }

    @Test
    void executeTools_handlesMalformedToolCallWithoutNpe() throws Exception {
        ExecutionContext executionContext = context();
        AgentsTaskParameters.AgentTool toolDef = new AgentsTaskParameters.AgentTool();
        toolDef.setSourceType(AgentsTaskParameters.AgentToolSource.TASK);
        toolDef.setName("fetch");
        toolDef.setTargetTaskId("http_1");

        List<ObjectNode> messages = new ArrayList<>();
        ObjectNode toolCall = objectMapper.createObjectNode();
        toolCall.put("id", "call-bad");

        AgentsTaskParameters params = new AgentsTaskParameters();
        Object mcpContext = invokePrefetchMcpTools(params, executionContext);

        boolean executed = invokeExecuteTools(
                List.of(toolCall),
                List.of(toolDef),
                new WorkflowExecution(),
                executionContext,
                messages,
                mcpContext,
                new int[]{0});

        assertThat(executed).isTrue();
        assertThat(messages.get(0).get("content").asText()).contains("missing function");
    }

    @Test
    void executeTools_reportsMissingMcpCredential() throws Exception {
        ExecutionContext executionContext = context();
        AgentsTaskParameters params = new AgentsTaskParameters();
        AgentsTaskParameters.AgentTool toolDef = mcpTool("missing-cred", "search");
        params.setTools(List.of(toolDef));
        Object mcpContext = invokePrefetchMcpTools(params, executionContext);

        List<ObjectNode> messages = new ArrayList<>();
        ObjectNode toolCall = objectMapper.createObjectNode();
        toolCall.put("id", "call-1");
        ObjectNode function = toolCall.putObject("function");
        function.put("name", "mcp__search");
        function.put("arguments", "{}");

        invokeExecuteTools(
                List.of(toolCall),
                List.of(toolDef),
                new WorkflowExecution(),
                executionContext,
                messages,
                mcpContext,
                new int[]{0});

        assertThat(messages.get(0).get("content").asText()).contains("MCP credential");
        verify(mcpToolInvoker, never()).callTool(any(), anyMap(), any(), anyMap(), anyInt());
    }

    @Test
    void prefetchMcpTools_fetchesEachCredentialOnce() throws Exception {
        ExecutionContext executionContext = context();
        IntegrationCredential credential = new IntegrationCredential();
        credential.setId("cred-1");
        credential.setName("Server");
        credential.setCredentials(Map.of("token", "secret"));

        when(variableResolver.resolveString("cred-1", executionContext)).thenReturn("cred-1");
        when(credentialProvider.resolveCredential("cred-1", null, executionContext)).thenReturn(Optional.of(credential));
        when(mcpToolDiscoveryService.listTools(eq(credential), anyMap())).thenReturn(List.of(
                new McpToolDescriptor("search", "Search", Map.of()),
                new McpToolDescriptor("fetch", "Fetch", Map.of())));

        AgentsTaskParameters params = new AgentsTaskParameters();
        params.setTools(List.of(
                mcpTool("cred-1", "search"),
                mcpTool("cred-1", "fetch")));

        Object mcpContext = invokePrefetchMcpTools(params, executionContext);

        Method findRemoteTool = mcpContext.getClass().getDeclaredMethod("findRemoteTool", String.class, String.class);
        findRemoteTool.setAccessible(true);
        Optional<?> remoteTool = (Optional<?>) findRemoteTool.invoke(mcpContext, "cred-1", "search");
        assertThat(remoteTool).isPresent();
        verify(mcpToolDiscoveryService).listTools(eq(credential), anyMap());
    }

    private AgentsTaskParameters.AgentTool mcpTool(String credentialId, String remoteToolName) {
        AgentsTaskParameters.AgentTool tool = new AgentsTaskParameters.AgentTool();
        tool.setSourceType(AgentsTaskParameters.AgentToolSource.MCP);
        tool.setCredentialId(credentialId);
        tool.setRemoteToolName(remoteToolName);
        return tool;
    }

    private ExecutionContext context() {
        WorkflowDefinition definition = new WorkflowDefinition();
        definition.setTasks(List.of());

        WorkflowTask agentTask = new WorkflowTask();
        agentTask.setTaskId("agent-1");
        agentTask.setType(TaskType.AGENTS_TASK);

        return ExecutionContext.builder()
                .workflowExecutionId("exec-1")
                .workflowDefinition(definition)
                .workflowVariables(new HashMap<>())
                .taskOutputs(new HashMap<>())
                .build();
    }

    private boolean invokeExecuteTools(
            List<ObjectNode> toolCalls,
            List<AgentsTaskParameters.AgentTool> toolsDef,
            WorkflowExecution execution,
            ExecutionContext context,
            List<ObjectNode> messages,
            Object mcpContext,
            int[] mcpCallCount) throws Exception {
        Method method = AgentsTaskExecutor.class.getDeclaredMethod(
                "executeTools",
                List.class,
                List.class,
                WorkflowExecution.class,
                ExecutionContext.class,
                List.class,
                Class.forName("com.app.core.executors.AgentsTaskExecutor$McpPrefetchedContext"),
                int[].class);
        method.setAccessible(true);
        return (boolean) method.invoke(
                executor, toolCalls, toolsDef, execution, context, messages, mcpContext, mcpCallCount);
    }

    private Object invokePrefetchMcpTools(AgentsTaskParameters params, ExecutionContext context) throws Exception {
        Method method = AgentsTaskExecutor.class.getDeclaredMethod("prefetchMcpTools", AgentsTaskParameters.class, ExecutionContext.class);
        method.setAccessible(true);
        return method.invoke(executor, params, context);
    }

}
