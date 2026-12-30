package com.app.common.entity;

import com.app.common.constant.ExecutionType;
import com.app.common.constant.WorkflowExecutionStatus;
import com.app.common.enums.WorkflowAuditAction;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.model.audit.WorkflowAuditChange;
import com.app.common.model.rule.Operator;
import com.app.common.model.rule.RuleCondition;
import com.app.common.model.rule.RuleGroup;
import com.app.common.model.task.TaskType;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.task.parameters.ConditionalTaskParameters;
import com.app.common.model.task.parameters.HttpTaskParameters;
import com.app.common.model.task.parameters.IteratorTaskParameters;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookConfig;
import com.app.common.model.trigger.WebhookInboundConfig;
import com.app.common.model.trigger.WebhookVerificationMode;
import com.app.common.model.variable.VariableType;
import com.app.common.model.variable.VariableValue;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class WorkflowVersioningEntitySerializationTest {

    private static ObjectMapper createMapper() {
        return new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    @Test
    void workflowDefinition_legacyDefaultsAreNullAndUnknownFieldsIgnored() throws Exception {
        ObjectMapper mapper = createMapper();

        WorkflowDefinition empty = new WorkflowDefinition();
        assertThat(empty.getDraftVersion()).isNull();
        assertThat(empty.getPublishedVersion()).isNull();
        assertThat(empty.getStatus()).isNull();
        assertThat(empty.isHasUnpublishedChanges()).isFalse();

        String legacyJson = """
                {
                  "id": "wf-legacy",
                  "organizationId": "org-1",
                  "name": "Legacy Flow",
                  "legacyExtraField": "ignored"
                }
                """;
        WorkflowDefinition legacy = mapper.readValue(legacyJson, WorkflowDefinition.class);
        assertThat(legacy.getId()).isEqualTo("wf-legacy");
        assertThat(legacy.getOrganizationId()).isEqualTo("org-1");
        assertThat(legacy.getDraftVersion()).isNull();
        assertThat(legacy.getPublishedVersion()).isNull();
        assertThat(legacy.getStatus()).isNull();
        assertThat(legacy.isHasUnpublishedChanges()).isFalse();
    }

    @Test
    void workflowDefinition_andWorkflowVersion_roundTripPolymorphicTasksAndInstants() throws Exception {
        ObjectMapper mapper = createMapper();
        Instant acceptedAt = Instant.parse("2026-12-24T20:00:00Z");
        Instant publishedAt = Instant.parse("2026-12-24T20:10:00Z");

        WorkflowTask childHttp = new WorkflowTask();
        childHttp.setTaskId("child_http");
        childHttp.setType(TaskType.HTTP_TASK);
        HttpTaskParameters httpParams = new HttpTaskParameters();
        httpParams.setUrl("https://api.example.com/items");
        httpParams.setMethod("GET");
        childHttp.setParameters(httpParams);

        IteratorTaskParameters iteratorParams = new IteratorTaskParameters();
        iteratorParams.setLoopOver("{{$input.items}}");
        iteratorParams.setActions(List.of(childHttp));
        iteratorParams.setDoneNextTaskId("cond_1");

        WorkflowTask iteratorTask = new WorkflowTask();
        iteratorTask.setTaskId("iter_1");
        iteratorTask.setType(TaskType.ITERATOR_TASK);
        iteratorTask.setParameters(iteratorParams);

        ConditionalTaskParameters conditionalParams = ConditionalTaskParameters.builder()
                .branches(List.of(ConditionalTaskParameters.Branch.builder()
                        .name("high")
                        .rules(RuleGroup.builder()
                                .conditions(List.of(RuleCondition.builder()
                                        .field("score")
                                        .operator(Operator.GREATER_THAN)
                                        .value(10)
                                        .build()))
                                .build())
                        .nextTaskId("done_1")
                        .build()))
                .defaultNextTaskId("fallback_1")
                .build();

        WorkflowTask conditionalTask = new WorkflowTask();
        conditionalTask.setTaskId("cond_1");
        conditionalTask.setType(TaskType.CONDITIONAL);
        conditionalTask.setParameters(conditionalParams);

        TriggerConfig trigger = TriggerConfig.builder()
                .type(TriggerType.WEBHOOK)
                .webhook(WebhookConfig.builder()
                        .inbound(WebhookInboundConfig.builder()
                                .verificationMode(WebhookVerificationMode.NONE)
                                .openAcceptedBy("user-1")
                                .openAcceptedAt(acceptedAt)
                                .build())
                        .build())
                .build();

        WorkflowDefinition.NodePosition pos = new WorkflowDefinition.NodePosition();
        pos.setX(120.5);
        pos.setY(240.0);
        pos.setDisplayName("Loop");
        pos.setStudioDoneWire("cond_1");

        WorkflowDefinition.WorkflowInput input = new WorkflowDefinition.WorkflowInput();
        input.setName("items");
        input.setType(VariableType.ARRAY);
        input.setRequired(true);
        input.setDefaultValue(List.of("a", "b"));

        WorkflowDefinition definition = WorkflowDefinition.builder()
                .id("wf-1")
                .organizationId("org-1")
                .name("Order Pipeline")
                .tasks(List.of(iteratorTask, conditionalTask))
                .trigger(trigger)
                .layout(Map.of("iter_1", pos))
                .variables(Map.of("env", VariableValue.ofString("env", "prod")))
                .inputs(List.of(input))
                .integrationId("int-1")
                .useCaseTitle("Orders")
                .useCaseDescription("Processes orders")
                .draftVersion(2)
                .publishedVersion(1)
                .status(WorkflowStatus.PUBLISHED)
                .hasUnpublishedChanges(true)
                .build();

        String defJson = mapper.writeValueAsString(definition);
        WorkflowDefinition restoredDef = mapper.readValue(defJson, WorkflowDefinition.class);
        assertThat(restoredDef).isEqualTo(definition);
        assertThat(restoredDef.getTasks().get(0).getParameters()).isInstanceOf(IteratorTaskParameters.class);
        assertThat(restoredDef.getTasks().get(1).getParameters()).isInstanceOf(ConditionalTaskParameters.class);
        assertThat(restoredDef.getTrigger().getWebhook().getInbound().getOpenAcceptedAt()).isEqualTo(acceptedAt);

        WorkflowVersion version = WorkflowVersion.builder()
                .id("ver-1")
                .organizationId("org-1")
                .workflowDefinitionId("wf-1")
                .version(1)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .name("Order Pipeline")
                .tasks(List.of(iteratorTask, conditionalTask))
                .trigger(trigger)
                .layout(Map.of("iter_1", pos))
                .variables(Map.of("env", VariableValue.ofString("env", "prod")))
                .inputs(List.of(input))
                .integrationId("int-1")
                .useCaseTitle("Orders")
                .useCaseDescription("Processes orders")
                .publishedAt(publishedAt)
                .publishedBy("user-1")
                .publishedByEmail("user@example.com")
                .changeNote("Initial publish")
                .restoredFromVersion(null)
                .build();
        version.setCreatedBy("user-1");
        version.setLastModifiedBy("user-1");
        version.setCreatedAt(publishedAt);
        version.setUpdatedAt(publishedAt);

        String verJson = mapper.writeValueAsString(version);
        WorkflowVersion restoredVer = mapper.readValue(verJson, WorkflowVersion.class);
        assertThat(restoredVer).isEqualTo(version);
        assertThat(restoredVer.getSnapshotType()).isEqualTo(WorkflowVersionSnapshotType.PUBLISHED);
        assertThat(restoredVer.getPublishedAt()).isEqualTo(publishedAt);
    }

    @Test
    void auditLog_execution_andTriggerMcpLog_roundTrip() throws Exception {
        ObjectMapper mapper = createMapper();
        Instant now = Instant.parse("2026-12-24T20:15:30Z");

        WorkflowAuditLog auditLog = WorkflowAuditLog.builder()
                .id("audit-1")
                .organizationId("org-1")
                .workflowDefinitionId("wf-1")
                .workflowName("Order Pipeline")
                .action(WorkflowAuditAction.VERSION_RESTORED)
                .actorUserId("user-1")
                .actorEmail("user@example.com")
                .version(3)
                .publishedVersion(2)
                .restoredFromVersion(1)
                .summary("Restored version 1")
                .changes(List.of(WorkflowAuditChange.builder()
                        .field("tasks")
                        .changeType("MODIFIED")
                        .detail("Restored 2 tasks")
                        .build()))
                .timestamp(now)
                .build();

        WorkflowAuditLog restoredAudit = mapper.readValue(mapper.writeValueAsString(auditLog), WorkflowAuditLog.class);
        assertThat(restoredAudit).isEqualTo(auditLog);

        WorkflowExecution execution = new WorkflowExecution();
        execution.setId("exec-1");
        execution.setOrganizationId("org-1");
        execution.setWorkflowDefinitionId("wf-1");
        execution.setWorkflowVersion(2);
        execution.setExecutionType(ExecutionType.ASYNC);
        execution.setStatus(WorkflowExecutionStatus.QUEUED);

        WorkflowExecution restoredExec = mapper.readValue(mapper.writeValueAsString(execution), WorkflowExecution.class);
        assertThat(restoredExec.getWorkflowVersion()).isEqualTo(2);

        TriggerMcpLog mcpLog = TriggerMcpLog.builder()
                .id("mcp-1")
                .organizationId("org-1")
                .registrationId("reg-1")
                .workflowDefinitionId("wf-1")
                .endpoint("/mcp/reg-1")
                .toolName("run_order")
                .authSuccess(true)
                .success(true)
                .timestamp(now)
                .durationMs(42L)
                .build();

        TriggerMcpLog restoredMcp = mapper.readValue(mapper.writeValueAsString(mcpLog), TriggerMcpLog.class);
        assertThat(restoredMcp.getOrganizationId()).isEqualTo("org-1");
    }
}
