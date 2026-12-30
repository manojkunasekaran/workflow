package com.app.api.service;

import com.app.api.service.mcp.McpTriggerRegistrationService;
import com.app.api.service.webhook.WebhookRegistrationService;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.model.trigger.TriggerType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Delegates trigger activation to the appropriate runtime services.
 * Schedule triggers use {@link WorkflowSchedulerService#syncSchedule};
 * poll triggers use {@link WorkflowSchedulerService#syncPollTrigger};
 * webhook triggers use {@link WebhookRegistrationService};
 * MCP triggers use {@link McpTriggerRegistrationService}.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TriggerActivationServiceImpl implements TriggerActivationService {

    private final WorkflowSchedulerService schedulerService;
    private final WebhookRegistrationService webhookRegistrationService;
    private final McpTriggerRegistrationService mcpTriggerRegistrationService;

    @Override
    public void sync(WorkflowDefinition definition) {
        TriggerType targetType = definition.getTrigger() != null ? definition.getTrigger().getType() : null;

        // Phase 1: Deactivate all non-target trigger types BEFORE Phase 2 upserts the target TriggerType,
        // because TriggerRegistration is keyed 1:1 by workflowDefinitionId.
        if (targetType != TriggerType.SCHEDULE) {
            schedulerService.cancelSchedule(definition.getId());
        }
        if (targetType != TriggerType.POLL) {
            schedulerService.syncPollTrigger(definition);
        }
        if (targetType != TriggerType.WEBHOOK) {
            webhookRegistrationService.deactivate(definition.getId());
        }
        if (targetType != TriggerType.MCP) {
            mcpTriggerRegistrationService.deactivate(definition.getId());
        }

        // Phase 2: Upsert / activate the target trigger type.
        if (targetType == TriggerType.SCHEDULE) {
            schedulerService.syncSchedule(definition);
        } else if (targetType == TriggerType.POLL) {
            schedulerService.syncPollTrigger(definition);
        } else if (targetType == TriggerType.WEBHOOK) {
            webhookRegistrationService.sync(definition);
        } else if (targetType == TriggerType.MCP) {
            mcpTriggerRegistrationService.sync(definition);
        }
    }

    @Override
    public void deactivate(String definitionId) {
        schedulerService.cancelSchedule(definitionId);
        schedulerService.cancelPollTrigger(definitionId);
        webhookRegistrationService.deactivate(definitionId);
        mcpTriggerRegistrationService.deactivate(definitionId);
        log.debug("Deactivated triggers for workflow definition {}", definitionId);
    }
}
