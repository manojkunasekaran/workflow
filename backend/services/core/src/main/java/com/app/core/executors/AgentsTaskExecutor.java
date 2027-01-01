package com.app.core.executors;

import com.app.common.entity.IntegrationCredential;
import com.app.common.entity.WorkflowExecution;
import com.app.common.model.mcp.McpToolDescriptor;
import com.app.common.model.task.TaskType;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.task.execution.AgentsTaskExecutionData;
import com.app.common.model.task.execution.TaskExecutionResult;
import com.app.common.model.task.parameters.AgentsTaskParameters;
import com.app.core.model.ExecutionContext;
import com.app.core.service.CredentialProvider;
import com.app.core.service.TaskExecutor;
import com.app.core.service.VariableResolver;
import com.app.execution.events.ExecutionEvent;
import com.app.execution.events.ExecutionEventPublisher;
import com.app.capability.mcp.api.McpToolDiscoveryService;
import com.app.capability.mcp.api.McpToolInvoker;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.app.core.executors.llm.LlmProviderAdapter;
import com.app.core.executors.llm.LlmCredentialBinding;
import com.app.core.model.llm.LlmRequestContext;
import com.app.core.model.llm.LlmResponse;
import com.app.core.model.llm.LlmStreamChunk;
import com.app.common.entity.LlmProviderType;


import org.springframework.context.annotation.Lazy;

@Slf4j
@Component
public class AgentsTaskExecutor implements TaskExecutor {

    private final CredentialProvider credentialProvider;
    private final VariableResolver variableResolver;
    private final ObjectMapper objectMapper;
    private final ExecutionEventPublisher eventPublisher;
    private final List<LlmProviderAdapter> adapters;
    private final McpToolDiscoveryService mcpToolDiscoveryService;
    private final McpToolInvoker mcpToolInvoker;
    
    @org.springframework.beans.factory.annotation.Autowired
    @Lazy
    private com.app.core.service.WorkflowEngine workflowEngine;

    private final HttpClient httpClient;

    @org.springframework.beans.factory.annotation.Value("${workflow.ai.max-loops:20}")
    private int maxAllowedLoops = 20;
    @org.springframework.beans.factory.annotation.Value("${workflow.ai.max-output-tokens:8192}")
    private int maxAllowedOutputTokens = 8192;
    @org.springframework.beans.factory.annotation.Value("${workflow.ai.max-tools-per-call:64}")
    private int maxAllowedToolsPerCall = 64;
    @org.springframework.beans.factory.annotation.Value("${workflow.ai.max-mcp-calls:50}")
    private int maxAllowedMcpCalls = 50;
    @org.springframework.beans.factory.annotation.Value("${workflow.ai.max-mcp-timeout-seconds:120}")
    private int maxAllowedMcpTimeoutSeconds = 120;
    @org.springframework.beans.factory.annotation.Value("${workflow.ai.max-response-bytes-per-turn:1048576}")
    private int maxResponseBytesPerTurn = 1_048_576;
    @org.springframework.beans.factory.annotation.Value("${workflow.ai.max-response-bytes-per-run:4194304}")
    private int maxResponseBytesPerRun = 4_194_304;
    @org.springframework.beans.factory.annotation.Value("${workflow.ai.max-sse-line-bytes:65536}")
    private int maxSseLineBytes = 65_536;
    @org.springframework.beans.factory.annotation.Value("${workflow.ai.max-decoded-provider-bytes-per-turn:262144}")
    private int maxDecodedBytesPerTurn = 262_144;
    @org.springframework.beans.factory.annotation.Value("${workflow.ai.max-decoded-provider-bytes-per-run:1048576}")
    private int maxDecodedBytesPerRun = 1_048_576;
    @org.springframework.beans.factory.annotation.Value("${workflow.ai.provider-turn-timeout-seconds:120}")
    private int providerTurnTimeoutSeconds = 120;
    @org.springframework.beans.factory.annotation.Value("${workflow.ai.provider-body-idle-timeout-seconds:20}")
    private int providerBodyIdleTimeoutSeconds = 20;

    @org.springframework.beans.factory.annotation.Autowired
    public AgentsTaskExecutor(CredentialProvider credentialProvider, VariableResolver variableResolver,
                              ObjectMapper objectMapper, ExecutionEventPublisher eventPublisher,
                              List<LlmProviderAdapter> adapters, McpToolDiscoveryService mcpToolDiscoveryService,
                              McpToolInvoker mcpToolInvoker) {
        this(credentialProvider, variableResolver, objectMapper, eventPublisher, adapters,
                mcpToolDiscoveryService, mcpToolInvoker, HttpClient.newBuilder()
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .connectTimeout(Duration.ofSeconds(10))
                        .build());
    }

    // Explicit transport seam for synthetic request/response tests; production constructs its own client.
    AgentsTaskExecutor(CredentialProvider credentialProvider, VariableResolver variableResolver,
                       ObjectMapper objectMapper, ExecutionEventPublisher eventPublisher,
                       List<LlmProviderAdapter> adapters, McpToolDiscoveryService mcpToolDiscoveryService,
                       McpToolInvoker mcpToolInvoker, HttpClient httpClient) {
        this.credentialProvider = credentialProvider;
        this.variableResolver = variableResolver;
        this.objectMapper = objectMapper;
        this.eventPublisher = eventPublisher;
        this.adapters = adapters;
        this.mcpToolDiscoveryService = mcpToolDiscoveryService;
        this.mcpToolInvoker = mcpToolInvoker;
        this.httpClient = httpClient;
    }

    @Override
    public boolean canExecute(TaskType taskType) {
        return TaskType.AGENTS_TASK == taskType;
    }

    @Override
    public TaskExecutionResult execute(WorkflowTask task, WorkflowExecution execution, ExecutionContext context) {
        log.info("Starting execution of AGENTS Task: {}", task.getTaskId());

        if (!(task.getParameters() instanceof AgentsTaskParameters params)) {
            throw new IllegalArgumentException("Invalid parameters for AGENTS task");
        }

        if (context == null || context.getOrganizationId() == null || context.getOrganizationId().isBlank()) {
            return deniedCredential();
        }
        int maxLoops = "SINGLE_CALL".equals(params.getAgentMode()) ? 1
                : params.getMaxLoops() != null ? params.getMaxLoops() : 10;
        int maxTokens = params.getMaxTokens() != null ? params.getMaxTokens() : 1024;
        if (!validProviderByteLimits() || maxLoops < 1 || maxLoops > maxAllowedLoops
                || maxTokens < 1 || maxTokens > maxAllowedOutputTokens
                || (params.getTools() != null && params.getTools().size() > maxAllowedToolsPerCall)
                || params.maxMcpToolCallsPerRunOrDefault() < 0
                || params.maxMcpToolCallsPerRunOrDefault() > maxAllowedMcpCalls
                || params.mcpToolCallTimeoutSecondsOrDefault() < 1
                || params.mcpToolCallTimeoutSecondsOrDefault() > maxAllowedMcpTimeoutSeconds) {
            return TaskExecutionResult.builder().status(TaskExecutionResult.Status.FAILED)
                    .errorMessage("AI task exceeds configured execution limits").build();
        }
        String providerUrl = resolveString(params.getProviderUrl(), null, context);
        String model = resolveString(params.getModel(), "gpt-3.5-turbo", context);
        String systemPrompt = resolveString(params.getSystemPrompt(), "", context);
        String userPrompt = resolveString(params.getUserPrompt(), "", context);

        IntegrationCredential credential;
        try {
            credential = resolveLlmCredential(params.getCredentialId(), context);
        } catch (RuntimeException ex) {
            // Repository/decryption failures at the credential boundary must not propagate raw causes.
            log.warn("AI provider credential resolution failed");
            return deniedCredential();
        }

        LlmCredentialBinding binding;
        try {
            binding = LlmCredentialBinding.resolve(credential, context.getOrganizationId(),
                    context.getUserId(), providerUrl, model, Boolean.TRUE.equals(params.getStream()));
        } catch (IllegalArgumentException ex) {
            return deniedCredential();
        }

        LlmProviderType providerType = binding.providerType();
        String baseUrl = binding.endpoint().toString();
        String apiKey = binding.apiKey();
        Map<String, String> extraHeaders = binding.extraHeaders();

        final LlmProviderType finalProviderType = providerType;
        LlmProviderAdapter adapter = adapters.stream().filter(a -> a.supports(finalProviderType)).findFirst()
                .orElseThrow(() -> new IllegalStateException("No adapter found for provider type " + finalProviderType));

        List<ObjectNode> messages = new ArrayList<>();
        if (!systemPrompt.isEmpty()) {
            messages.add(createMessage("system", systemPrompt));
        }
        if (!userPrompt.isEmpty()) {
            messages.add(createMessage("user", userPrompt));
        }
        
        McpPrefetchedContext mcpContext = prefetchMcpTools(params, context);
        List<ObjectNode> shapedTools = new ArrayList<>();
        if (params.getTools() != null && !params.getTools().isEmpty()) {
            for (AgentsTaskParameters.AgentTool toolDef : params.getTools()) {
                ObjectNode toolNode = objectMapper.createObjectNode();
                toolNode.put("type", "function");
                ObjectNode functionNode = toolNode.putObject("function");

                if (AgentsTaskParameters.isMcpTool(toolDef)) {
                    String credentialName = mcpContext.credentialName(toolDef.getCredentialId());
                    functionNode.put("name", AgentsTaskParameters.resolveLlmToolName(toolDef, credentialName));
                    Optional<McpToolDescriptor> remoteTool = mcpContext.findRemoteTool(
                            toolDef.getCredentialId(), toolDef.getRemoteToolName());
                    if (remoteTool.isPresent()) {
                        McpToolDescriptor descriptor = remoteTool.get();
                        String description = toolDef.getDescription() != null && !toolDef.getDescription().isBlank()
                                ? toolDef.getDescription()
                                : (descriptor.getDescription() != null ? descriptor.getDescription() : "");
                        functionNode.put("description", description);
                        if (descriptor.getInputSchema() != null && !descriptor.getInputSchema().isEmpty()) {
                            functionNode.set("parameters", objectMapper.valueToTree(descriptor.getInputSchema()));
                        } else {
                            functionNode.set("parameters", objectMapper.createObjectNode().put("type", "object"));
                        }
                    } else {
                        log.warn("Configured MCP tool could not be discovered");
                        functionNode.put("description", toolDef.getDescription() != null ? toolDef.getDescription() : "");
                        functionNode.set("parameters", objectMapper.createObjectNode().put("type", "object"));
                    }
                    shapedTools.add(toolNode);
                    continue;
                }

                functionNode.put("name", toolDef.getName());
                functionNode.put("description", toolDef.getDescription() != null ? toolDef.getDescription() : "");
                boolean hasSchema = toolDef.getInputSchema() != null && !toolDef.getInputSchema().isEmpty();
                WorkflowTask targetTask = toolDef.getTargetTaskId() != null ? context.getWorkflowDefinition().getTasks().stream()
                        .filter(t -> t.getTaskId().equals(toolDef.getTargetTaskId()))
                        .findFirst()
                        .orElse(null) : null;

                if (!hasSchema && targetTask != null) {
                    try {
                        String targetParamsJson = objectMapper.writeValueAsString(targetTask.getParameters());
                        java.util.regex.Pattern p = java.util.regex.Pattern.compile("\\{\\{\\$" + java.util.regex.Pattern.quote(toolDef.getTargetTaskId()) + "\\.([a-zA-Z0-9_\\-]+)\\}\\}");
                        java.util.regex.Matcher m = p.matcher(targetParamsJson);
                        ObjectNode propertiesNode = objectMapper.createObjectNode();
                        ArrayNode requiredNode = objectMapper.createArrayNode();
                        while (m.find()) {
                            String varName = m.group(1);
                            if (!propertiesNode.has(varName)) {
                                propertiesNode.set(varName, objectMapper.createObjectNode().put("type", "string"));
                                requiredNode.add(varName);
                            }
                        }
                        ObjectNode schemaNode = objectMapper.createObjectNode().put("type", "object");
                        schemaNode.set("properties", propertiesNode);
                        if (requiredNode.size() > 0) {
                            schemaNode.set("required", requiredNode);
                        }
                        functionNode.set("parameters", schemaNode);
                    } catch (Exception e) {
                        log.warn("Failed to generate agent tool schema");
                        functionNode.set("parameters", objectMapper.createObjectNode().put("type", "object"));
                    }
                } else if (hasSchema) {
                    functionNode.set("parameters", objectMapper.valueToTree(toolDef.getInputSchema()));
                } else {
                    functionNode.set("parameters", objectMapper.createObjectNode().put("type", "object"));
                }
                shapedTools.add(toolNode);
            }
        }

        int loopCount = 0;
        int[] mcpCallCount = new int[]{0};
        boolean pendingToolContinuation = false;
        boolean toolCallsNotExecuted = false;

        int[] promptTokensHolder = new int[]{0};
        int[] completionTokensHolder = new int[]{0};
        String finalGeneratedText = "";
        Map<String, Object> lastResponseBody = null;
        boolean isStream = Boolean.TRUE.equals(params.getStream());
        ProviderRunBudget runBudget = new ProviderRunBudget(maxResponseBytesPerRun, maxDecodedBytesPerRun);

        while (loopCount < maxLoops) {
            loopCount++;

            LlmRequestContext ctx = LlmRequestContext.builder()
                    .baseUrl(baseUrl)
                    .model(model)
                    .messages(messages)
                    .tools(shapedTools)
                    .temperature(params.getTemperature())
                    .maxTokens(maxTokens)
                    .stream(isStream)
                    .apiKey(apiKey)
                    .extraHeaders(extraHeaders)
                    .build();

            try {
                HttpRequest request = adapter.buildRequest(ctx);
                binding.requireMatchingOrigin(request.uri());

                ProviderTurnBudget turnBudget = new ProviderTurnBudget(runBudget, maxResponseBytesPerTurn, maxDecodedBytesPerTurn);
                if (isStream) {
                    HttpResponse<InputStream> response = sendProvider(request, runBudget);
                    
                    StringBuilder accumulatedText = new StringBuilder();
                    List<ObjectNode> toolCalls = new ArrayList<>();
                    Map<Integer, StringBuilder> argumentBuilders = new HashMap<>();
                    
                    int[] turnPromptTokens = {0};
                    int[] turnCompletionTokens = {0};
                    try (var body = new BufferedInputStream(response.body())) {
                        requireSuccessfulStatus(response.statusCode());
                        BoundedSseLines lines = new BoundedSseLines(body, turnBudget, maxSseLineBytes);
                        String line;
                        while ((line = lines.next()) != null) {
                            try {
                                LlmStreamChunk chunk = adapter.parseStreamChunk(line);
                                if (chunk != null) {
                                    if (chunk.getPromptTokens() != null) {
                                        turnPromptTokens[0] = checkedUsage(chunk.getPromptTokens());
                                    }
                                    if (chunk.getCompletionTokens() != null) {
                                        turnCompletionTokens[0] = checkedUsage(chunk.getCompletionTokens());
                                    }
                                    if (chunk.getText() != null) {
                                        turnBudget.decoded(chunk.getText());
                                        accumulatedText.append(chunk.getText());
                                        eventPublisher.publish(ExecutionEvent.chunk(execution.getId(), task.getTaskId(), chunk.getText()));
                                    }
                                    if (chunk.getToolCalls() != null) {
                                        for (ObjectNode tcDelta : chunk.getToolCalls()) {
                                            JsonNode indexNode = tcDelta.get("index");
                                            if (indexNode != null && !indexNode.isNull()
                                                    && (!indexNode.isIntegralNumber() || !indexNode.canConvertToInt())) {
                                                throw new ProviderLimitException();
                                            }
                                            int index = indexNode != null && !indexNode.isNull()
                                                    ? indexNode.intValue() : toolCalls.size();
                                            if (index < 0 || index >= maxAllowedToolsPerCall) {
                                                throw new ProviderLimitException();
                                            }
                                            while (toolCalls.size() <= index) {
                                                toolCalls.add(objectMapper.createObjectNode());
                                            }
                                            ObjectNode tc = toolCalls.get(index);
                                            copyBoundedText(tcDelta, tc, "id", turnBudget);
                                            copyBoundedText(tcDelta, tc, "type", turnBudget);
                                            if (tcDelta.has("function")) {
                                                if (!tc.has("function")) tc.set("function", objectMapper.createObjectNode());
                                                ObjectNode func = (ObjectNode) tc.get("function");
                                                JsonNode funcDelta = tcDelta.get("function");
                                                copyBoundedText(funcDelta, func, "name", turnBudget);
                                                if (funcDelta.hasNonNull("arguments")) {
                                                    String delta = boundedText(funcDelta.get("arguments"), turnBudget);
                                                    argumentBuilders.computeIfAbsent(index, ignored -> new StringBuilder()).append(delta);
                                                }
                                            }
                                        }
                                    }
                                }
                            } catch (ProviderLimitException e) {
                                throw e;
                            } catch (Exception e) {
                                log.warn("Error parsing provider SSE chunk");
                            }
                        }
                    }
                    // Materialize arguments once after the bounded stream, never quadratic concatenation.
                    argumentBuilders.forEach((index, args) -> ((ObjectNode) toolCalls.get(index).get("function")).put("arguments", args.toString()));
                    promptTokensHolder[0] = Math.addExact(promptTokensHolder[0], turnPromptTokens[0]);
                    completionTokensHolder[0] = Math.addExact(completionTokensHolder[0], turnCompletionTokens[0]);
                    Math.addExact(promptTokensHolder[0], completionTokensHolder[0]);
                    
                    if (!toolCalls.isEmpty()) {
                        ObjectNode assistantMsg = objectMapper.createObjectNode();
                        assistantMsg.put("role", "assistant");
                        if (accumulatedText.length() > 0) assistantMsg.put("content", accumulatedText.toString());
                        ArrayNode tca = assistantMsg.putArray("tool_calls");
                        toolCalls.forEach(tca::add);
                        messages.add(assistantMsg);
                        
                        boolean executedAny = executeTools(toolCalls, params.getTools(), execution, context, messages, mcpContext, mcpCallCount);
                        if (!executedAny) {
                            toolCallsNotExecuted = true;
                            pendingToolContinuation = false;
                            break;
                        }
                        pendingToolContinuation = true;
                    } else {
                        pendingToolContinuation = false;
                        finalGeneratedText = accumulatedText.toString();
                        break;
                    }
                } else {
                    HttpResponse<InputStream> response = sendProvider(request, runBudget);
                    String responseText;
                    try (var body = new BufferedInputStream(response.body())) {
                        requireSuccessfulStatus(response.statusCode());
                        responseText = readBoundedBody(body, turnBudget);
                    }
                    LlmResponse llmResponse = adapter.parseResponse(responseText);
                    if (llmResponse.getGeneratedText() != null) turnBudget.decoded(llmResponse.getGeneratedText());
                    lastResponseBody = llmResponse.getRawResponseBody();
                    
                    if (llmResponse.getPromptTokens() != null) {
                        promptTokensHolder[0] = Math.addExact(promptTokensHolder[0], checkedUsage(llmResponse.getPromptTokens()));
                    }
                    if (llmResponse.getCompletionTokens() != null) {
                        completionTokensHolder[0] = Math.addExact(completionTokensHolder[0], checkedUsage(llmResponse.getCompletionTokens()));
                    }

                    Math.addExact(promptTokensHolder[0], completionTokensHolder[0]);
                    if (llmResponse.getToolCalls() != null && llmResponse.getToolCalls().size() > maxAllowedToolsPerCall) {
                        throw new ProviderLimitException();
                    }
                    if (llmResponse.getToolCalls() != null && !llmResponse.getToolCalls().isEmpty()) {
                        for (ObjectNode toolCall : llmResponse.getToolCalls()) {
                            chargeToolCall(toolCall, turnBudget);
                        }
                        ObjectNode assistantMsg = objectMapper.createObjectNode();
                        assistantMsg.put("role", "assistant");
                        if (llmResponse.getGeneratedText() != null && !llmResponse.getGeneratedText().isEmpty()) {
                            assistantMsg.put("content", llmResponse.getGeneratedText());
                        }
                        ArrayNode tca = assistantMsg.putArray("tool_calls");
                        llmResponse.getToolCalls().forEach(tca::add);
                        messages.add(assistantMsg);

                        boolean executedAny = executeTools(llmResponse.getToolCalls(), params.getTools(), execution, context, messages, mcpContext, mcpCallCount);
                        if (!executedAny) {
                            toolCallsNotExecuted = true;
                            pendingToolContinuation = false;
                            break;
                        }
                        pendingToolContinuation = true;
                    } else {
                        pendingToolContinuation = false;
                        finalGeneratedText = llmResponse.getGeneratedText();
                        break;
                    }
                }
            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                log.warn("AGENTS request failed");
                return TaskExecutionResult.builder()
                        .status(TaskExecutionResult.Status.FAILED)
                        .errorMessage("AGENTS request failed")
                        .build();
            }
        }

        boolean loopExhausted = pendingToolContinuation && loopCount >= maxLoops;
        String warning = null;
        if (loopExhausted) {
            warning = "Agent loop limit (" + maxLoops + ") reached while the model requested additional tool calls";
        } else if (toolCallsNotExecuted) {
            warning = "Model requested tool calls but no agent tools were configured or executed";
        }

        int promptTokens = promptTokensHolder[0];
        int completionTokens = completionTokensHolder[0];
        AgentsTaskExecutionData executionData = AgentsTaskExecutionData.builder()
                .modelUsed(model)
                .promptTokens(promptTokens)
                .completionTokens(completionTokens)
                .totalTokens(promptTokens + completionTokens)
                .responseBody(lastResponseBody)
                .generatedText(finalGeneratedText)
                .loopExhausted(loopExhausted)
                .warning(warning)
                .build();

        return TaskExecutionResult.builder()
                .status(TaskExecutionResult.Status.COMPLETED)
                .executionData(executionData)
                .output(buildOutput(executionData))
                .build();
    }

    private boolean executeTools(List<ObjectNode> toolCalls, List<AgentsTaskParameters.AgentTool> toolsDef,
                               WorkflowExecution execution, ExecutionContext context, List<ObjectNode> messages,
                               McpPrefetchedContext mcpContext, int[] mcpCallCount) {
        if (toolsDef == null || toolsDef.isEmpty()) return false;
        
        boolean executedAny = false;
        for (ObjectNode tc : toolCalls) {
            String toolCallId = tc.has("id") ? tc.get("id").asText() : "call_" + System.currentTimeMillis();
            JsonNode funcNode = tc.get("function");
            if (funcNode == null || !funcNode.isObject()) {
                log.warn("Provider tool call missing function payload");
                ObjectNode toolMessage = objectMapper.createObjectNode();
                toolMessage.put("role", "tool");
                toolMessage.put("tool_call_id", toolCallId);
                toolMessage.put("content", "Error: Invalid tool call from model (missing function).");
                messages.add(toolMessage);
                executedAny = true;
                continue;
            }
            ObjectNode func = (ObjectNode) funcNode;
            if (!func.has("name") || func.get("name").isNull() || func.get("name").asText().isBlank()) {
                log.warn("Provider tool call missing function name");
                ObjectNode toolMessage = objectMapper.createObjectNode();
                toolMessage.put("role", "tool");
                toolMessage.put("tool_call_id", toolCallId);
                toolMessage.put("content", "Error: Invalid tool call from model (missing tool name).");
                messages.add(toolMessage);
                executedAny = true;
                continue;
            }
            String name = func.get("name").asText();
            String arguments = func.has("arguments") ? func.get("arguments").asText() : "{}";
            
            AgentsTaskParameters.AgentTool tool = findToolByLlmName(toolsDef, name, mcpContext);
            
            String toolOutput = "";
            if (tool != null && AgentsTaskParameters.isMcpTool(tool)) {
                if (mcpCallCount[0] >= mcpContext.maxToolCallsPerRun()) {
                    toolOutput = "Error: Maximum MCP tool calls per run exceeded.";
                } else {
                    mcpCallCount[0]++;
                    try {
                        IntegrationCredential mcpCredential = mcpContext.credential(tool.getCredentialId());
                        if (mcpCredential == null) {
                            toolOutput = "Error: MCP credential unavailable.";
                        } else if (tool.getRemoteToolName() == null || tool.getRemoteToolName().isBlank()) {
                            toolOutput = "Error: MCP tool remoteToolName is required.";
                        } else {
                            Map<String, Object> parsedArgs = objectMapper.readValue(arguments, Map.class);
                            var result = mcpToolInvoker.callTool(
                                    mcpCredential,
                                    mcpCredential.getCredentials(),
                                    tool.getRemoteToolName(),
                                    parsedArgs,
                                    mcpContext.toolCallTimeoutSeconds());
                            toolOutput = objectMapper.writeValueAsString(result);
                        }
                    } catch (Exception e) {
                        log.warn("MCP tool execution failed");
                        toolOutput = "Error: MCP tool execution failed.";
                    }
                }
            } else if (tool != null && tool.getTargetTaskId() != null) {
                try {
                    WorkflowTask targetTask = context.getWorkflowDefinition().getTasks().stream()
                            .filter(t -> t.getTaskId().equals(tool.getTargetTaskId()))
                            .findFirst()
                            .orElse(null);
                            
                    if (targetTask != null) {
                        Map<String, Object> parsedArgs = objectMapper.readValue(arguments, Map.class);
                        context.getTaskOutputs().put(targetTask.getTaskId(), parsedArgs);
                        
                        TaskExecutionResult result = workflowEngine.executeSubTask(targetTask, execution, context);
                        if (result.getStatus() == TaskExecutionResult.Status.FAILED) {
                            toolOutput = "Error: Target task execution failed.";
                        } else if (result.getOutput() != null) {
                            toolOutput = objectMapper.writeValueAsString(result.getOutput());
                        } else {
                            toolOutput = "Task completed successfully with no output.";
                        }
                    } else {
                        toolOutput = "Error: Target task not found.";
                    }
                } catch (Exception e) {
                    log.warn("Agent tool execution failed");
                    toolOutput = "Error: Agent tool execution failed.";
                }
            } else {
                toolOutput = "Error: Tool definition or target task not found.";
            }
            
            ObjectNode toolMessage = objectMapper.createObjectNode();
            toolMessage.put("role", "tool");
            toolMessage.put("tool_call_id", toolCallId);
            toolMessage.put("content", toolOutput);
            messages.add(toolMessage);
            executedAny = true;
        }
        return executedAny;
    }

    private ObjectNode createMessage(String role, String content) {
        ObjectNode msg = objectMapper.createObjectNode();
        msg.put("role", role);
        msg.put("content", content);
        return msg;
    }

    private String resolveString(String value, String defaultVal, ExecutionContext context) {
        if (value == null || value.isEmpty()) return defaultVal;
        return variableResolver.resolveString(value, context);
    }

    private static TaskExecutionResult deniedCredential() {
        return TaskExecutionResult.builder().status(TaskExecutionResult.Status.FAILED)
                .errorMessage("An authorized AI provider connection and matching HTTPS endpoint are required")
                .build();
    }


    private HttpResponse<InputStream> sendProvider(HttpRequest request, ProviderRunBudget budget)
            throws IOException, InterruptedException {
        return ProviderResponseTransport.send(httpClient, request,
                Duration.ofSeconds(providerTurnTimeoutSeconds), Duration.ofSeconds(providerBodyIdleTimeoutSeconds),
                Math.min(maxResponseBytesPerTurn, budget.maxRaw - budget.raw));
    }

    private boolean validProviderByteLimits() {
        // Deployment may tune within fixed safety ceilings; invalid values fail before credentials/network.
        return between(maxResponseBytesPerTurn, 8_388_608) && between(maxResponseBytesPerRun, 33_554_432)
                && between(maxSseLineBytes, 262_144) && between(maxDecodedBytesPerTurn, 2_097_152)
                && between(maxDecodedBytesPerRun, 8_388_608)
                && between(providerTurnTimeoutSeconds, 300) && between(providerBodyIdleTimeoutSeconds, 120);
    }

    private static boolean between(int value, int ceiling) {
        return value > 0 && value <= ceiling;
    }

    private static void requireSuccessfulStatus(int status) {
        if (status < 200 || status >= 300) throw new IllegalStateException("Provider returned an unsuccessful status");
    }

    private static String readBoundedBody(InputStream body, ProviderTurnBudget budget) throws IOException {
        var bytes = new ByteArrayOutputStream();
        byte[] block = new byte[8192];
        int count;
        while ((count = body.read(block)) != -1) {
            budget.raw(count);
            bytes.write(block, 0, count);
        }
        return decodeUtf8(bytes.toByteArray());
    }

    private static String decodeUtf8(byte[] bytes) throws IOException {
        // Reject malformed UTF-8 rather than substitute replacement characters.
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
    }

    /** Byte-level bounded SSE lines: cap before accumulating/decoding any line. LF, CR, CRLF. */
    private static final class BoundedSseLines {
        private final InputStream body;
        private final ProviderTurnBudget budget;
        private final int lineLimit;
        private boolean skipLf;
        BoundedSseLines(InputStream body, ProviderTurnBudget budget, int lineLimit) {
            this.body = body; this.budget = budget; this.lineLimit = lineLimit;
        }
        String next() throws IOException {
            var line = new ByteArrayOutputStream();
            for (;;) {
                int value = body.read();
                if (value == -1) return line.size() == 0 ? null : decodeUtf8(line.toByteArray());
                budget.raw(1);
                if (skipLf) {
                    skipLf = false;
                    if (value == '\n') continue;
                }
                if (value == '\r' || value == '\n') {
                    skipLf = value == '\r';
                    return decodeUtf8(line.toByteArray());
                }
                if (line.size() >= lineLimit) throw new ProviderLimitException();
                line.write(value);
            }
        }
    }

    private static final class ProviderRunBudget {
        private final int maxRaw;
        private final int maxDecoded;
        private int raw;
        private int decoded;
        ProviderRunBudget(int maxRaw, int maxDecoded) { this.maxRaw = maxRaw; this.maxDecoded = maxDecoded; }
    }

    private static final class ProviderTurnBudget {
        private final ProviderRunBudget run;
        private final int maxRaw;
        private final int maxDecoded;
        private int raw;
        private int decoded;
        ProviderTurnBudget(ProviderRunBudget run, int maxRaw, int maxDecoded) {
            this.run = run; this.maxRaw = maxRaw; this.maxDecoded = maxDecoded;
        }
        void raw(int count) {
            if (count < 0 || count > maxRaw - raw || count > run.maxRaw - run.raw) throw new ProviderLimitException();
            raw += count;
            run.raw += count;
        }
        void decoded(String value) {
            if (!StandardCharsets.UTF_8.newEncoder().canEncode(value)) throw new ProviderLimitException();
            int count = value.getBytes(StandardCharsets.UTF_8).length;
            if (count > maxDecoded - decoded || count > run.maxDecoded - run.decoded) throw new ProviderLimitException();
            decoded += count;
            run.decoded += count;
        }
    }

    private static String boundedText(JsonNode node, ProviderTurnBudget budget) {
        if (!node.isTextual()) throw new ProviderLimitException();
        String value = node.textValue();
        budget.decoded(value);
        return value;
    }

    private static void copyBoundedText(JsonNode source, ObjectNode target, String field, ProviderTurnBudget budget) {
        if (source.hasNonNull(field)) target.put(field, boundedText(source.get(field), budget));
    }

    private static void chargeToolCall(ObjectNode call, ProviderTurnBudget budget) {
        for (String field : List.of("id", "type")) if (call.hasNonNull(field)) boundedText(call.get(field), budget);
        JsonNode function = call.get("function");
        if (function == null || !function.isObject()) return; // existing generic invalid-tool handling
        for (String field : List.of("name", "arguments")) {
            if (function.hasNonNull(field)) boundedText(function.get(field), budget);
        }
    }

    private static int checkedUsage(int count) {
        if (count < 0) throw new ProviderLimitException();
        return count;
    }

    private static final class ProviderLimitException extends RuntimeException { }

    private IntegrationCredential resolveLlmCredential(String credentialId, ExecutionContext context) {
        if (credentialId != null && !credentialId.isEmpty()) {
            String resolvedCredentialId = variableResolver.resolveString(credentialId, context);
            Optional<IntegrationCredential> credentialOpt = credentialProvider.resolveCredential(resolvedCredentialId, null, context);
            return credentialOpt.orElse(null);
        }
        return null;
    }

    private McpPrefetchedContext prefetchMcpTools(AgentsTaskParameters params, ExecutionContext context) {
        Map<String, IntegrationCredential> credentialsById = new HashMap<>();
        Map<String, List<McpToolDescriptor>> toolsByCredentialId = new HashMap<>();

        if (params.getTools() != null) {
            for (AgentsTaskParameters.AgentTool tool : params.getTools()) {
                if (!AgentsTaskParameters.isMcpTool(tool)) {
                    continue;
                }
                String credentialId = tool.getCredentialId();
                if (credentialId == null || credentialId.isBlank() || credentialsById.containsKey(credentialId)) {
                    continue;
                }
                String resolvedCredentialId = variableResolver.resolveString(credentialId, context);
                Optional<IntegrationCredential> credentialOpt = credentialProvider.resolveCredential(resolvedCredentialId, null, context);
                if (credentialOpt.isEmpty()) {
                    log.warn("MCP credential could not be resolved for prefetch");
                    continue;
                }
                IntegrationCredential credential = credentialOpt.get();
                credentialsById.put(credentialId, credential);
                try {
                    toolsByCredentialId.put(
                            credentialId,
                            mcpToolDiscoveryService.listTools(credential, credential.getCredentials()));
                } catch (Exception e) {
                    log.warn("Failed to prefetch MCP tools");
                    toolsByCredentialId.put(credentialId, List.of());
                }
            }
        }

        return new McpPrefetchedContext(
                credentialsById,
                toolsByCredentialId,
                params.mcpToolCallTimeoutSecondsOrDefault(),
                params.maxMcpToolCallsPerRunOrDefault());
    }

    private AgentsTaskParameters.AgentTool findToolByLlmName(
            List<AgentsTaskParameters.AgentTool> toolsDef,
            String llmName,
            McpPrefetchedContext mcpContext) {
        return toolsDef.stream()
                .filter(tool -> {
                    String credentialName = AgentsTaskParameters.isMcpTool(tool)
                            ? mcpContext.credentialName(tool.getCredentialId())
                            : null;
                    return AgentsTaskParameters.resolveLlmToolName(tool, credentialName).equals(llmName);
                })
                .findFirst()
                .orElse(null);
    }

    private record McpPrefetchedContext(
            Map<String, IntegrationCredential> credentialsById,
            Map<String, List<McpToolDescriptor>> toolsByCredentialId,
            int toolCallTimeoutSeconds,
            int maxToolCallsPerRun) {

        String credentialName(String credentialId) {
            IntegrationCredential credential = credentialsById.get(credentialId);
            return credential != null ? credential.getName() : "mcp";
        }

        IntegrationCredential credential(String credentialId) {
            return credentialsById.get(credentialId);
        }

        Optional<McpToolDescriptor> findRemoteTool(String credentialId, String remoteToolName) {
            if (remoteToolName == null || remoteToolName.isBlank()) {
                return Optional.empty();
            }
            return toolsByCredentialId.getOrDefault(credentialId, List.of()).stream()
                    .filter(tool -> remoteToolName.equals(tool.getName()))
                    .findFirst();
        }
    }
}
