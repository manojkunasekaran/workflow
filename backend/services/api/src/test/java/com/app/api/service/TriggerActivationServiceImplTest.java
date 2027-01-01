package com.app.api.service;

import com.app.api.service.mcp.McpTriggerRegistrationService;
import com.app.api.service.webhook.WebhookRegistrationService;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.model.trigger.McpTriggerConfig;
import com.app.common.model.trigger.PollConfig;
import com.app.common.model.trigger.ScheduleConfig;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class TriggerActivationServiceImplTest {

    @Mock
    private WorkflowSchedulerService schedulerService;

    @Mock
    private WebhookRegistrationService webhookRegistrationService;

    @Mock
    private McpTriggerRegistrationService mcpTriggerRegistrationService;

    private TriggerActivationServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new TriggerActivationServiceImpl(
                schedulerService, webhookRegistrationService, mcpTriggerRegistrationService);
    }

    @Test
    void sync_webhookToPoll_deactivatesWebhookBeforeSyncingPoll() {
        WorkflowDefinition pollDef = WorkflowDefinition.builder()
                .id("wf-1")
                .trigger(TriggerConfig.builder()
                        .type(TriggerType.POLL)
                        .poll(PollConfig.builder().active(true).build())
                        .build())
                .build();

        service.sync(pollDef);

        InOrder order = inOrder(schedulerService, webhookRegistrationService, mcpTriggerRegistrationService);
        order.verify(schedulerService).cancelSchedule("wf-1");
        order.verify(webhookRegistrationService).deactivate("wf-1");
        order.verify(mcpTriggerRegistrationService).deactivate("wf-1");
        order.verify(schedulerService).syncPollTrigger(pollDef);

        verify(webhookRegistrationService, never()).sync(pollDef);
        verify(mcpTriggerRegistrationService, never()).sync(pollDef);
    }

    @Test
    void sync_mcpToPoll_deactivatesMcpBeforeSyncingPoll() {
        WorkflowDefinition pollDef = WorkflowDefinition.builder()
                .id("wf-2")
                .trigger(TriggerConfig.builder()
                        .type(TriggerType.POLL)
                        .poll(PollConfig.builder().active(true).build())
                        .build())
                .build();

        service.sync(pollDef);

        InOrder order = inOrder(mcpTriggerRegistrationService, schedulerService);
        order.verify(mcpTriggerRegistrationService).deactivate("wf-2");
        order.verify(schedulerService).syncPollTrigger(pollDef);
    }

    @Test
    void sync_mcpToWebhook_deactivatesMcpBeforeSyncingWebhook() {
        WorkflowDefinition webhookDef = WorkflowDefinition.builder()
                .id("wf-3")
                .trigger(TriggerConfig.builder()
                        .type(TriggerType.WEBHOOK)
                        .webhook(WebhookConfig.builder().active(true).build())
                        .build())
                .build();

        service.sync(webhookDef);

        InOrder order = inOrder(schedulerService, mcpTriggerRegistrationService, webhookRegistrationService);
        order.verify(schedulerService).cancelSchedule("wf-3");
        order.verify(schedulerService).syncPollTrigger(webhookDef);
        order.verify(mcpTriggerRegistrationService).deactivate("wf-3");
        order.verify(webhookRegistrationService).sync(webhookDef);
    }

    @Test
    void sync_manualTrigger_deactivatesAllAndActivatesNone() {
        WorkflowDefinition manualDef = WorkflowDefinition.builder()
                .id("wf-4")
                .trigger(TriggerConfig.builder().type(TriggerType.MANUAL).build())
                .build();

        service.sync(manualDef);

        verify(schedulerService).cancelSchedule("wf-4");
        verify(schedulerService).syncPollTrigger(manualDef);
        verify(webhookRegistrationService).deactivate("wf-4");
        verify(mcpTriggerRegistrationService).deactivate("wf-4");

        verify(schedulerService, never()).syncSchedule(manualDef);
        verify(webhookRegistrationService, never()).sync(manualDef);
        verify(mcpTriggerRegistrationService, never()).sync(manualDef);
    }

    @Test
    void sync_scheduleTrigger_deactivatesNonScheduleThenSyncsSchedule() {
        WorkflowDefinition scheduleDef = WorkflowDefinition.builder()
                .id("wf-5")
                .trigger(TriggerConfig.builder()
                        .type(TriggerType.SCHEDULE)
                        .schedule(ScheduleConfig.builder().active(true).cronExpression("0 0 * * * *").build())
                        .build())
                .build();

        service.sync(scheduleDef);

        InOrder order = inOrder(schedulerService, webhookRegistrationService, mcpTriggerRegistrationService);
        order.verify(schedulerService).syncPollTrigger(scheduleDef);
        order.verify(webhookRegistrationService).deactivate("wf-5");
        order.verify(mcpTriggerRegistrationService).deactivate("wf-5");
        order.verify(schedulerService).syncSchedule(scheduleDef);
    }

    @Test
    void sync_mcpTrigger_deactivatesNonMcpThenSyncsMcp() {
        WorkflowDefinition mcpDef = WorkflowDefinition.builder()
                .id("wf-6")
                .trigger(TriggerConfig.builder()
                        .type(TriggerType.MCP)
                        .mcp(McpTriggerConfig.builder().active(true).toolName("run_it").build())
                        .build())
                .build();

        service.sync(mcpDef);

        InOrder order = inOrder(schedulerService, webhookRegistrationService, mcpTriggerRegistrationService);
        order.verify(schedulerService).cancelSchedule("wf-6");
        order.verify(schedulerService).syncPollTrigger(mcpDef);
        order.verify(webhookRegistrationService).deactivate("wf-6");
        order.verify(mcpTriggerRegistrationService).sync(mcpDef);
    }
}
