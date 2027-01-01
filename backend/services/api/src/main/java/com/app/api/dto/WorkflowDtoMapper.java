package com.app.api.dto;

import com.app.common.entity.TriggerMcpLog;
import com.app.common.entity.WorkflowAuditLog;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.model.trigger.PollConfig;
import com.app.common.model.trigger.PollHttpConfig;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookConfig;
import com.app.common.model.trigger.WebhookDeliveryMode;
import com.app.common.model.trigger.WebhookInboundConfig;
import com.app.common.model.trigger.WebhookVerificationMode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Pure mapping helper between persistence entities and explicit REST DTOs,
 * including inbound webhook secret masking/unwrapping.
 */
public final class WorkflowDtoMapper {

    public static final String MASKED_SECRET = "••••••••";
    private static final Pattern MASKED_SECRET_PATTERN = Pattern.compile("^[•*]+$");

    private WorkflowDtoMapper() {
    }

    public record MappedWorkflowInput(WorkflowDefinition definition, Boolean hasInboundSecret) {
    }

    public static boolean isMaskedSecret(String value) {
        return value != null && !value.isBlank() && MASKED_SECRET_PATTERN.matcher(value.trim()).matches();
    }

    public static MappedWorkflowInput toEntityInput(WorkflowDefinitionRequest request) {
        if (request == null) {
            return new MappedWorkflowInput(new WorkflowDefinition(), null);
        }
        Boolean hasInboundSecret = null;
        TriggerConfig trigger = null;
        WorkflowDefinitionRequest.TriggerConfigRequest reqTrigger = request.getTrigger();
        if (reqTrigger != null) {
            WebhookConfig webhook = null;
            WorkflowDefinitionRequest.WebhookConfigRequest reqWebhook = reqTrigger.getWebhook();
            if (reqWebhook != null) {
                WebhookInboundConfig inbound = null;
                WorkflowDefinitionRequest.WebhookInboundConfigRequest reqInbound = reqWebhook.getInbound();
                if (reqInbound != null) {
                    hasInboundSecret = reqInbound.getHasInboundSecret();
                    inbound = WebhookInboundConfig.builder()
                            .verificationMode(reqInbound.getVerificationMode() != null
                                    ? reqInbound.getVerificationMode()
                                    : WebhookVerificationMode.HMAC_SHA256)
                            .headerName(reqInbound.getHeaderName())
                            .timestampHeaderName(reqInbound.getTimestampHeaderName())
                            .secret(reqInbound.getSecret())
                            .eventIdPath(reqInbound.getEventIdPath())
                            .payloadPath(reqInbound.getPayloadPath())
                            .ignoreDuplicates(reqInbound.getIgnoreDuplicates() == null || reqInbound.getIgnoreDuplicates())
                            .challengeQueryParam(reqInbound.getChallengeQueryParam())
                            .challengeResponseField(reqInbound.getChallengeResponseField())
                            .build();
                }
                webhook = WebhookConfig.builder()
                        .deliveryMode(reqWebhook.getDeliveryMode() != null
                                ? reqWebhook.getDeliveryMode()
                                : WebhookDeliveryMode.PASSIVE)
                        .path(reqWebhook.getPath() != null ? reqWebhook.getPath() : "")
                        .method(reqWebhook.getMethod() != null ? reqWebhook.getMethod() : "POST")
                        .active(reqWebhook.getActive() == null || reqWebhook.getActive())
                        .inbound(inbound)
                        .subscribeHttp(reqWebhook.getSubscribeHttp())
                        .unsubscribeHttp(reqWebhook.getUnsubscribeHttp())
                        .subscriptionIdPath(reqWebhook.getSubscriptionIdPath())
                        .connectorId(reqWebhook.getConnectorId())
                        .connectorTriggerId(reqWebhook.getConnectorTriggerId())
                        .connectorInputs(reqWebhook.getConnectorInputs() != null
                                ? new HashMap<>(reqWebhook.getConnectorInputs())
                                : new HashMap<>())
                        .build();
            }
            trigger = TriggerConfig.builder()
                    .type(reqTrigger.getType() != null ? reqTrigger.getType() : TriggerType.MANUAL)
                    .webhook(webhook)
                    .schedule(reqTrigger.getSchedule())
                    .poll(reqTrigger.getPoll())
                    .mcp(reqTrigger.getMcp())
                    .form(reqTrigger.getForm())
                    .build();
        }

        WorkflowDefinition definition = new WorkflowDefinition();
        definition.setName(request.getName());
        definition.setTasks(request.getTasks());
        definition.setTrigger(trigger);
        definition.setLayout(request.getLayout());
        definition.setVariables(request.getVariables());
        definition.setInputs(request.getInputs());
        return new MappedWorkflowInput(definition, hasInboundSecret);
    }

    public static WorkflowDefinitionResponse toResponse(WorkflowDefinition entity) {
        if (entity == null) {
            return null;
        }
        return WorkflowDefinitionResponse.builder()
                .id(entity.getId())
                .organizationId(entity.getOrganizationId())
                .name(entity.getName())
                .tasks(entity.getTasks())
                .trigger(toTriggerResponse(entity.getTrigger()))
                .inputs(entity.getInputs())
                .variables(entity.getVariables())
                .layout(entity.getLayout())
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .createdBy(entity.getCreatedBy())
                .lastModifiedBy(entity.getLastModifiedBy())
                .integrationId(entity.getIntegrationId())
                .useCaseTitle(entity.getUseCaseTitle())
                .useCaseDescription(entity.getUseCaseDescription())
                .draftVersion(entity.getDraftVersion())
                .publishedVersion(entity.getPublishedVersion())
                .status(entity.getStatus())
                .hasUnpublishedChanges(entity.isHasUnpublishedChanges())
                .build();
    }

    public static WorkflowVersionSummaryResponse toVersionSummaryResponse(WorkflowVersion version) {
        if (version == null) {
            return null;
        }
        return WorkflowVersionSummaryResponse.builder()
                .id(version.getId())
                .workflowDefinitionId(version.getWorkflowDefinitionId())
                .version(version.getVersion())
                .snapshotType(version.getSnapshotType())
                .name(version.getName())
                .taskCount(version.getTasks() != null ? version.getTasks().size() : 0)
                .triggerType(version.getTrigger() != null ? version.getTrigger().getType() : null)
                .publishedAt(version.getPublishedAt())
                .publishedBy(version.getPublishedBy())
                .publishedByEmail(version.getPublishedByEmail())
                .changeNote(version.getChangeNote())
                .restoredFromVersion(version.getRestoredFromVersion())
                .build();
    }

    public static WorkflowVersionResponse toVersionResponse(WorkflowVersion version) {
        if (version == null) {
            return null;
        }
        return WorkflowVersionResponse.builder()
                .id(version.getId())
                .workflowDefinitionId(version.getWorkflowDefinitionId())
                .version(version.getVersion())
                .snapshotType(version.getSnapshotType())
                .name(version.getName())
                .taskCount(version.getTasks() != null ? version.getTasks().size() : 0)
                .triggerType(version.getTrigger() != null ? version.getTrigger().getType() : null)
                .publishedAt(version.getPublishedAt())
                .publishedBy(version.getPublishedBy())
                .publishedByEmail(version.getPublishedByEmail())
                .changeNote(version.getChangeNote())
                .restoredFromVersion(version.getRestoredFromVersion())
                .tasks(version.getTasks())
                .trigger(toTriggerResponse(version.getTrigger()))
                .layout(version.getLayout())
                .variables(version.getVariables())
                .inputs(version.getInputs())
                .integrationId(version.getIntegrationId())
                .useCaseTitle(version.getUseCaseTitle())
                .useCaseDescription(version.getUseCaseDescription())
                .build();
    }

    public static WorkflowAuditLogResponse toAuditResponse(WorkflowAuditLog audit) {
        if (audit == null) {
            return null;
        }
        return WorkflowAuditLogResponse.builder()
                .id(audit.getId())
                .organizationId(audit.getOrganizationId())
                .workflowDefinitionId(audit.getWorkflowDefinitionId())
                .workflowName(audit.getWorkflowName())
                .action(audit.getAction())
                .actorUserId(audit.getActorUserId())
                .actorEmail(audit.getActorEmail())
                .version(audit.getVersion())
                .publishedVersion(audit.getPublishedVersion())
                .restoredFromVersion(audit.getRestoredFromVersion())
                .summary(audit.getSummary())
                .changes(audit.getChanges())
                .timestamp(audit.getTimestamp())
                .build();
    }

    public static McpAuditLogResponse toMcpAuditResponse(TriggerMcpLog entry) {
        if (entry == null) {
            return null;
        }
        return McpAuditLogResponse.builder()
                .id(entry.getId())
                .registrationId(entry.getRegistrationId())
                .workflowDefinitionId(entry.getWorkflowDefinitionId())
                .endpoint(entry.getEndpoint())
                .toolName(entry.getToolName())
                .authSuccess(entry.isAuthSuccess())
                .success(entry.isSuccess())
                .error(entry.getError())
                .executionId(entry.getExecutionId())
                .timestamp(entry.getTimestamp())
                .durationMs(entry.getDurationMs())
                .build();
    }

    public static WorkflowDefinitionResponse.TriggerConfigResponse toTriggerResponse(TriggerConfig trigger) {
        if (trigger == null) {
            return null;
        }
        return WorkflowDefinitionResponse.TriggerConfigResponse.builder()
                .type(trigger.getType())
                .webhook(toWebhookResponse(trigger.getWebhook()))
                .schedule(trigger.getSchedule())
                .poll(maskPollConfig(trigger.getPoll()))
                .mcp(trigger.getMcp())
                .form(trigger.getForm())
                .build();
    }

    private static WorkflowDefinitionResponse.WebhookConfigResponse toWebhookResponse(WebhookConfig webhook) {
        if (webhook == null) {
            return null;
        }
        return WorkflowDefinitionResponse.WebhookConfigResponse.builder()
                .deliveryMode(webhook.getDeliveryMode())
                .path(webhook.getPath())
                .method(webhook.getMethod())
                .active(webhook.isActive())
                .inbound(toInboundResponse(webhook.getInbound()))
                .subscribeHttp(maskHttpConfig(webhook.getSubscribeHttp()))
                .unsubscribeHttp(maskHttpConfig(webhook.getUnsubscribeHttp()))
                .subscriptionIdPath(webhook.getSubscriptionIdPath())
                .connectorId(webhook.getConnectorId())
                .connectorTriggerId(webhook.getConnectorTriggerId())
                .connectorInputs(webhook.getConnectorInputs())
                .build();
    }

    private static PollConfig maskPollConfig(PollConfig poll) {
        if (poll == null) {
            return null;
        }
        return PollConfig.builder()
                .active(poll.isActive())
                .schedule(poll.getSchedule())
                .semantics(poll.getSemantics())
                .epoch(poll.getEpoch())
                .epochDate(poll.getEpochDate())
                .runMode(poll.getRunMode())
                .http(maskHttpConfig(poll.getHttp()))
                .detection(poll.getDetection())
                .filters(poll.getFilters() != null ? new ArrayList<>(poll.getFilters()) : null)
                .connectorId(poll.getConnectorId())
                .connectorTriggerId(poll.getConnectorTriggerId())
                .connectorInputs(poll.getConnectorInputs() != null ? new HashMap<>(poll.getConnectorInputs()) : null)
                .build();
    }

    private static PollHttpConfig maskHttpConfig(PollHttpConfig http) {
        if (http == null) {
            return null;
        }
        Map<String, String> maskedHeaders = null;
        if (http.getHeaders() != null) {
            maskedHeaders = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : http.getHeaders().entrySet()) {
                String key = entry.getKey();
                String val = entry.getValue();
                if (isSensitiveHeader(key) && val != null && !val.isBlank()) {
                    maskedHeaders.put(key, MASKED_SECRET);
                } else {
                    maskedHeaders.put(key, val);
                }
            }
        }
        return PollHttpConfig.builder()
                .url(http.getUrl())
                .method(http.getMethod())
                .headers(maskedHeaders)
                .body(http.getBody())
                .timeoutMs(http.getTimeoutMs())
                .credentialId(http.getCredentialId())
                .build();
    }

    public static boolean isSensitiveHeader(String headerName) {
        if (headerName == null) {
            return false;
        }
        String lower = headerName.toLowerCase(Locale.ROOT);
        return lower.contains("auth")
                || lower.contains("secret")
                || lower.contains("token")
                || lower.contains("key")
                || lower.contains("password")
                || lower.contains("cookie");
    }

    private static WorkflowDefinitionResponse.WebhookInboundConfigResponse toInboundResponse(WebhookInboundConfig inbound) {
        if (inbound == null) {
            return null;
        }
        boolean hasSecret = inbound.getSecret() != null && !inbound.getSecret().isBlank();
        return WorkflowDefinitionResponse.WebhookInboundConfigResponse.builder()
                .verificationMode(inbound.getVerificationMode())
                .headerName(inbound.getHeaderName())
                .timestampHeaderName(inbound.getTimestampHeaderName())
                .secret(hasSecret ? MASKED_SECRET : null)
                .hasInboundSecret(hasSecret)
                .eventIdPath(inbound.getEventIdPath())
                .payloadPath(inbound.getPayloadPath())
                .ignoreDuplicates(inbound.isIgnoreDuplicates())
                .challengeQueryParam(inbound.getChallengeQueryParam())
                .challengeResponseField(inbound.getChallengeResponseField())
                .openAcceptedBy(inbound.getOpenAcceptedBy())
                .openAcceptedAt(inbound.getOpenAcceptedAt())
                .build();
    }
}
