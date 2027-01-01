package com.app.api.dto;

import com.app.common.entity.WorkflowDefinition;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.trigger.FormTriggerConfig;
import com.app.common.model.trigger.McpTriggerConfig;
import com.app.common.model.trigger.PollConfig;
import com.app.common.model.trigger.PollHttpConfig;
import com.app.common.model.trigger.ScheduleConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookDeliveryMode;
import com.app.common.model.trigger.WebhookVerificationMode;
import com.app.common.model.variable.VariableValue;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * Explicit request DTO for creating and updating workflow definitions.
 * Server-owned fields (id, organizationId, draftVersion, publishedVersion, status,
 * hasUnpublishedChanges, integrationId, useCaseTitle, useCaseDescription) are
 * intentionally omitted and ignored.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class WorkflowDefinitionRequest {

    private String name;
    private List<WorkflowTask> tasks;
    private TriggerConfigRequest trigger;
    private Map<String, WorkflowDefinition.NodePosition> layout;
    private Map<String, VariableValue> variables;
    private List<WorkflowDefinition.WorkflowInput> inputs;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class TriggerConfigRequest {
        private TriggerType type;
        private WebhookConfigRequest webhook;
        private ScheduleConfig schedule;
        private PollConfig poll;
        private McpTriggerConfig mcp;
        private FormTriggerConfig form;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class WebhookConfigRequest {
        private WebhookDeliveryMode deliveryMode;
        private String path;
        private String method;
        private Boolean active;
        private WebhookInboundConfigRequest inbound;
        private PollHttpConfig subscribeHttp;
        private PollHttpConfig unsubscribeHttp;
        private String subscriptionIdPath;
        private String connectorId;
        private String connectorTriggerId;
        private Map<String, String> connectorInputs;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class WebhookInboundConfigRequest {
        private WebhookVerificationMode verificationMode;
        private String headerName;
        private String timestampHeaderName;
        private String secret;
        private Boolean hasInboundSecret;
        private String eventIdPath;
        private String payloadPath;
        private Boolean ignoreDuplicates;
        private String challengeQueryParam;
        private String challengeResponseField;
    }
}
