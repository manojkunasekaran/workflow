package com.app.persistence.service;

import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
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
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkflowVersionSnapshotMapperTest {

    private final WorkflowVersionSnapshotMapper mapper = new WorkflowVersionSnapshotMapper();

    @Test
    void toSnapshot_andToReadOnlyDefinition_preserveFieldsAndDeepCopyIsolate() {
        Instant acceptedAt = Instant.parse("2026-12-24T19:30:00Z");

        WorkflowTask childHttp = new WorkflowTask();
        childHttp.setTaskId("child_http");
        childHttp.setType(TaskType.HTTP_TASK);
        HttpTaskParameters childParams = new HttpTaskParameters();
        childParams.setUrl("https://api.example.com/v1/orders");
        childParams.setMethod("POST");
        childHttp.setParameters(childParams);

        IteratorTaskParameters iterParams = new IteratorTaskParameters();
        iterParams.setLoopOver("{{$input.items}}");
        iterParams.setActions(new ArrayList<>(List.of(childHttp)));
        iterParams.setDoneNextTaskId("cond_1");

        WorkflowTask iterTask = new WorkflowTask();
        iterTask.setTaskId("iter_1");
        iterTask.setType(TaskType.ITERATOR_TASK);
        iterTask.setParameters(iterParams);

        ConditionalTaskParameters condParams = ConditionalTaskParameters.builder()
                .branches(new ArrayList<>(List.of(ConditionalTaskParameters.Branch.builder()
                        .name("priority")
                        .rules(RuleGroup.builder()
                                .conditions(new ArrayList<>(List.of(RuleCondition.builder()
                                        .field("tier")
                                        .operator(Operator.EQUALS)
                                        .value("gold")
                                        .build())))
                                .build())
                        .nextTaskId("end_1")
                        .build())))
                .defaultNextTaskId("fallback_1")
                .build();

        WorkflowTask condTask = new WorkflowTask();
        condTask.setTaskId("cond_1");
        condTask.setType(TaskType.CONDITIONAL);
        condTask.setParameters(condParams);

        TriggerConfig trigger = TriggerConfig.builder()
                .type(TriggerType.WEBHOOK)
                .webhook(WebhookConfig.builder()
                        .inbound(WebhookInboundConfig.builder()
                                .verificationMode(WebhookVerificationMode.NONE)
                                .openAcceptedBy("admin-1")
                                .openAcceptedAt(acceptedAt)
                                .build())
                        .build())
                .build();

        WorkflowDefinition.NodePosition pos = new WorkflowDefinition.NodePosition();
        pos.setX(100.0);
        pos.setY(200.0);
        pos.setDisplayName("Iterator");
        pos.setStudioDoneWire("cond_1");

        WorkflowDefinition.WorkflowInput input = new WorkflowDefinition.WorkflowInput();
        input.setName("items");
        input.setType(VariableType.ARRAY);
        input.setRequired(true);

        WorkflowDefinition draft = WorkflowDefinition.builder()
                .id("wf-1")
                .organizationId("org-1")
                .name("Original Name")
                .tasks(new ArrayList<>(List.of(iterTask, condTask)))
                .trigger(trigger)
                .layout(new HashMap<>(Map.of("iter_1", pos)))
                .variables(new HashMap<>(Map.of("mode", VariableValue.ofString("mode", "fast"))))
                .inputs(new ArrayList<>(List.of(input)))
                .integrationId("int-1")
                .useCaseTitle("Orders")
                .useCaseDescription("Sync orders")
                .draftVersion(2)
                .status(WorkflowStatus.DRAFT)
                .hasUnpublishedChanges(true)
                .build();
        draft.setCreatedBy("creator-1");
        draft.setLastModifiedBy("creator-1");

        WorkflowVersion snapshot = mapper.toSnapshot(
                draft,
                3,
                WorkflowVersionSnapshotType.PUBLISHED,
                "user-1",
                "user@example.com",
                "Release v3",
                null);

        assertThat(snapshot.getOrganizationId()).isEqualTo("org-1");
        assertThat(snapshot.getWorkflowDefinitionId()).isEqualTo("wf-1");
        assertThat(snapshot.getVersion()).isEqualTo(3);
        assertThat(snapshot.getSnapshotType()).isEqualTo(WorkflowVersionSnapshotType.PUBLISHED);
        assertThat(snapshot.getPublishedBy()).isEqualTo("user-1");
        assertThat(snapshot.getPublishedByEmail()).isEqualTo("user@example.com");
        assertThat(snapshot.getChangeNote()).isEqualTo("Release v3");
        assertThat(snapshot.getPublishedAt()).isNotNull();
        assertThat(snapshot.getTrigger().getWebhook().getInbound().getOpenAcceptedAt()).isEqualTo(acceptedAt);

        // Mutate the source draft deeply AFTER snapshot creation
        draft.setName("Mutated Draft Name");
        ((HttpTaskParameters) ((IteratorTaskParameters) draft.getTasks().get(0).getParameters())
                .getActions().get(0).getParameters()).setUrl("https://mutated.example.com");
        ((ConditionalTaskParameters) draft.getTasks().get(1).getParameters())
                .getBranches().get(0).getRules().getConditions().get(0).setValue("silver");
        draft.getTrigger().getWebhook().getInbound().setOpenAcceptedAt(Instant.parse("2027-01-01T00:00:00Z"));
        draft.getLayout().get("iter_1").setX(999.0);
        draft.getVariables().get("mode").setValue("slow");
        draft.getInputs().get(0).setName("mutated_items");

        // Snapshot must remain untouched
        assertThat(snapshot.getName()).isEqualTo("Original Name");
        IteratorTaskParameters snapIter = (IteratorTaskParameters) snapshot.getTasks().get(0).getParameters();
        assertThat(((HttpTaskParameters) snapIter.getActions().get(0).getParameters()).getUrl())
                .isEqualTo("https://api.example.com/v1/orders");
        ConditionalTaskParameters snapCond = (ConditionalTaskParameters) snapshot.getTasks().get(1).getParameters();
        assertThat(snapCond.getBranches().get(0).getRules().getConditions().get(0).getValue()).isEqualTo("gold");
        assertThat(snapshot.getTrigger().getWebhook().getInbound().getOpenAcceptedAt()).isEqualTo(acceptedAt);
        assertThat(snapshot.getLayout().get("iter_1").getX()).isEqualTo(100.0);
        assertThat(snapshot.getVariables().get("mode").getValue()).isEqualTo("fast");
        assertThat(snapshot.getInputs().get(0).getName()).isEqualTo("items");

        // Convert to read-only definition and verify mutation isolation in reverse too
        WorkflowDefinition readOnly = mapper.toReadOnlyDefinition(snapshot);
        assertThat(readOnly.getId()).isEqualTo("wf-1");
        assertThat(readOnly.getOrganizationId()).isEqualTo("org-1");
        assertThat(readOnly.getName()).isEqualTo("Original Name");
        assertThat(readOnly.getIntegrationId()).isEqualTo("int-1");
        assertThat(readOnly.getUseCaseTitle()).isEqualTo("Orders");
        assertThat(readOnly.getUseCaseDescription()).isEqualTo("Sync orders");
        assertThat(readOnly.getPublishedVersion()).isEqualTo(3);
        assertThat(readOnly.getStatus()).isEqualTo(WorkflowStatus.PUBLISHED);
        assertThat(readOnly.isHasUnpublishedChanges()).isFalse();
        assertThat(readOnly.getCreatedBy()).isEqualTo(snapshot.getCreatedBy());
        assertThat(readOnly.getLastModifiedBy()).isEqualTo(snapshot.getLastModifiedBy());
        assertThat(readOnly.getCreatedAt()).isEqualTo(snapshot.getCreatedAt());
        assertThat(readOnly.getUpdatedAt()).isEqualTo(snapshot.getUpdatedAt());
        assertThat(readOnly.getLayout().get("iter_1").getX()).isEqualTo(100.0);
        assertThat(readOnly.getVariables().get("mode").getValue()).isEqualTo("fast");
        assertThat(readOnly.getInputs()).hasSize(1);
        assertThat(readOnly.getInputs().get(0).getName()).isEqualTo("items");
        assertThat(readOnly.getTrigger().getWebhook().getInbound().getOpenAcceptedAt()).isEqualTo(acceptedAt);

        ((HttpTaskParameters) ((IteratorTaskParameters) readOnly.getTasks().get(0).getParameters())
                .getActions().get(0).getParameters()).setUrl("https://read-only-mutated.example.com");
        assertThat(((HttpTaskParameters) ((IteratorTaskParameters) snapshot.getTasks().get(0).getParameters())
                .getActions().get(0).getParameters()).getUrl())
                .isEqualTo("https://api.example.com/v1/orders");
    }

    @Test
    void applySnapshotToDraft_overwritesTargetFieldsWithoutMutatingSnapshot() {
        WorkflowTask task = new WorkflowTask();
        task.setTaskId("t1");
        task.setType(TaskType.HTTP_TASK);
        HttpTaskParameters http = new HttpTaskParameters();
        http.setUrl("https://v1.example.com");
        task.setParameters(http);

        WorkflowVersion snapshot = WorkflowVersion.builder()
                .organizationId("org-1")
                .workflowDefinitionId("wf-1")
                .version(1)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .name("Snapshot v1")
                .tasks(List.of(task))
                .integrationId("int-1")
                .useCaseTitle("Title v1")
                .useCaseDescription("Desc v1")
                .build();

        WorkflowDefinition targetDraft = WorkflowDefinition.builder()
                .id("wf-1")
                .organizationId("org-1")
                .name("Draft v2")
                .tasks(List.of())
                .build();

        mapper.applySnapshotToDraft(snapshot, targetDraft);

        assertThat(targetDraft.getName()).isEqualTo("Snapshot v1");
        assertThat(targetDraft.getTasks()).hasSize(1);
        assertThat(targetDraft.getIntegrationId()).isEqualTo("int-1");

        ((HttpTaskParameters) targetDraft.getTasks().get(0).getParameters()).setUrl("https://edited.example.com");
        assertThat(((HttpTaskParameters) snapshot.getTasks().get(0).getParameters()).getUrl())
                .isEqualTo("https://v1.example.com");
    }

    @Test
    void nullInputs_throwNullPointerException() {
        assertThatThrownBy(() -> mapper.toReadOnlyDefinition(null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> mapper.toSnapshot(null, 1, WorkflowVersionSnapshotType.PUBLISHED, "u", "e", null, null))
                .isInstanceOf(NullPointerException.class);
    }
}
