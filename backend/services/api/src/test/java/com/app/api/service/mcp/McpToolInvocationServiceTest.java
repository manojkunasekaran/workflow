package com.app.api.service.mcp;

import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.dto.McpToolCallResponse;
import com.app.api.service.WorkflowExecutionService;
import com.app.common.constant.ExecutionType;
import com.app.common.entity.TriggerRegistration;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowExecution;
import com.app.common.model.trigger.McpResponseMode;
import com.app.common.model.trigger.McpTriggerConfig;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class McpToolInvocationServiceTest {

    @Mock
    private WorkflowExecutionService executionService;

    private McpToolInvocationService service;

    @BeforeEach
    void setUp() {
        service = new McpToolInvocationService(executionService, new WorkflowApiProperties());
    }

    @Test
    void invoke_asyncAndSyncPassOrganizationIdAndPinnedPublishedVersion() {
        WorkflowDefinition asyncDef = WorkflowDefinition.builder()
                .id("wf-async")
                .organizationId("org-1")
                .publishedVersion(2)
                .trigger(TriggerConfig.builder()
                        .type(TriggerType.MCP)
                        .mcp(McpTriggerConfig.builder()
                                .toolName("async_tool")
                                .responseMode(McpResponseMode.EXECUTION_ID)
                                .build())
                        .build())
                .build();
        WorkflowExecution asyncExec = new WorkflowExecution();
        asyncExec.setId("exec-async");
        when(executionService.triggerExecutionForOrganization(
                eq("wf-async"), eq("org-1"), any(), eq(ExecutionType.ASYNC), eq(TriggerType.MCP), eq(2)))
                .thenReturn(asyncExec);

        McpToolCallResponse asyncResp = service.invoke(
                new McpToolCatalogService.ResolvedMcpTool(asyncDef, new TriggerRegistration()), Map.of());
        assertThat(asyncResp.getExecutionId()).isEqualTo("exec-async");

        WorkflowDefinition syncDef = WorkflowDefinition.builder()
                .id("wf-sync")
                .organizationId("org-1")
                .publishedVersion(3)
                .trigger(TriggerConfig.builder()
                        .type(TriggerType.MCP)
                        .mcp(McpTriggerConfig.builder()
                                .toolName("sync_tool")
                                .responseMode(McpResponseMode.TASK_OUTPUT)
                                .responseTaskId("t1")
                                .waitTimeoutSeconds(15)
                                .build())
                        .build())
                .build();
        WorkflowExecution syncExec = new WorkflowExecution();
        syncExec.setId("exec-sync");
        syncExec.setTaskOutputs(Map.of("t1", "done"));
        when(executionService.triggerSyncExecutionWithTimeoutForOrganization(
                eq("wf-sync"), eq("org-1"), any(), eq(TriggerType.MCP), eq(15L), eq(3)))
                .thenReturn(syncExec);

        McpToolCallResponse syncResp = service.invoke(
                new McpToolCatalogService.ResolvedMcpTool(syncDef, new TriggerRegistration()), Map.of());
        assertThat(syncResp.getExecutionId()).isEqualTo("exec-sync");
        assertThat(syncResp.getResult()).isEqualTo("done");
        verify(executionService).triggerSyncExecutionWithTimeoutForOrganization(
                eq("wf-sync"), eq("org-1"), any(), eq(TriggerType.MCP), eq(15L), eq(3));
    }
}
