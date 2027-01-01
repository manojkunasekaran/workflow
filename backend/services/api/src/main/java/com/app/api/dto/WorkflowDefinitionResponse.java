package com.app.api.dto;

import com.app.common.entity.WorkflowDefinition;
import com.app.common.enums.WorkflowStatus;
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
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Explicit response DTO for workflow definitions. Masks inbound webhook secrets
 * and exposes lifecycle versioning metadata.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class WorkflowDefinitionResponse {

    private String id;
    private String organizationId;
    private String name;
    private List<WorkflowTask> tasks;
    private TriggerConfigResponse trigger;
    private List<WorkflowDefinition.WorkflowInput> inputs;
    private Map<String, VariableValue> variables;
    private Map<String, WorkflowDefinition.NodePosition> layout;
    private Instant createdAt;
    private Instant updatedAt;
    private String createdBy;
    private String lastModifiedBy;
    private String integrationId;
    private String useCaseTitle;
    private String useCaseDescription;
    private Integer draftVersion;
    private Integer publishedVersion;
    private WorkflowStatus status;
    private boolean hasUnpublishedChanges;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TriggerConfigResponse {
        private TriggerType type;
        private WebhookConfigResponse webhook;
        private ScheduleConfig schedule;
        private PollConfig poll;
        private McpTriggerConfig mcp;
        private FormTriggerConfig form;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class WebhookConfigResponse {
        private WebhookDeliveryMode deliveryMode;
        private String path;
        private String method;
        private boolean active;
        private WebhookInboundConfigResponse inbound;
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
    public static class WebhookInboundConfigResponse {
        private WebhookVerificationMode verificationMode;
        private String headerName;
        private String timestampHeaderName;
        private String secret;
        private boolean hasInboundSecret;
        private String eventIdPath;
        private String payloadPath;
        private boolean ignoreDuplicates;
        private String challengeQueryParam;
        private String challengeResponseField;
        private String openAcceptedBy;
        private Instant openAcceptedAt;
    }
}
