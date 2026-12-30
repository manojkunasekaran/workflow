package com.app.api.service;

import com.app.api.context.AuthContext;
import com.app.api.dto.WorkflowAuditLogResponse;
import com.app.api.service.organization.OrganizationAccess;
import com.app.common.entity.UserAccount;
import com.app.common.entity.WorkflowAuditLog;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowAuditAction;
import com.app.common.enums.WorkflowStatus;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.exception.ValidationException;
import com.app.common.model.task.TaskType;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.trigger.PollConfig;
import com.app.common.model.trigger.PollHttpConfig;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookConfig;
import com.app.common.model.trigger.WebhookInboundConfig;
import com.app.common.model.trigger.WebhookVerificationMode;
import com.app.persistence.repository.UserAccountRepository;
import com.app.persistence.repository.WorkflowAuditLogRepository;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WorkflowAuditServiceTest {

    private static final String ORG_ID = "org-1";

    @Mock
    private WorkflowAuditLogRepository auditLogRepository;

    @Mock
    private WorkflowDefinitionRepository workflowDefinitionRepository;

    @Mock
    private UserAccountRepository userAccountRepository;

    @Mock
    private OrganizationAccess organizationAccess;

    private WorkflowAuditService service;

    @BeforeEach
    void setUp() {
        lenient().when(organizationAccess.requireOrganizationId()).thenReturn(ORG_ID);
        lenient().when(auditLogRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        service = new WorkflowAuditService(
                auditLogRepository,
                workflowDefinitionRepository,
                userAccountRepository,
                organizationAccess);
    }

    @AfterEach
    void tearDown() {
        AuthContext.clear();
    }

    @Test
    void recordAllEightActions_capturesActorAndRedactsSecrets() {
        ObjectId userId = new ObjectId();
        AuthContext.set(userId, "sess-1", false);
        UserAccount user = new UserAccount();
        user.setId(userId);
        user.setEmail("actor@example.com");
        when(userAccountRepository.findById(userId)).thenReturn(Optional.of(user));

        WorkflowDefinition def1 = baseWorkflow("wf-1", "Order Sync", "super-secret-1", "Bearer poll-secret-1");
        WorkflowAuditLog created = service.recordCreated(def1);
        assertThat(created.getAction()).isEqualTo(WorkflowAuditAction.CREATED);
        assertThat(created.getActorUserId()).isEqualTo(userId.toHexString());
        assertThat(created.getActorEmail()).isEqualTo("actor@example.com");

        WorkflowDefinition def2 = baseWorkflow("wf-1", "Order Sync v2", "super-secret-2", "Bearer poll-secret-2");
        def2.setDraftVersion(2);
        def2.setTasks(List.of(task("t1"), task("t2")));
        def2.getTrigger().getWebhook().setPath("/new-hook");
        WorkflowAuditLog updated = service.recordDraftUpdated(def1, def2);
        assertThat(updated.getAction()).isEqualTo(WorkflowAuditAction.DRAFT_UPDATED);
        String serializedChanges = updated.getChanges().toString();
        assertThat(serializedChanges).doesNotContain("super-secret-1");
        assertThat(serializedChanges).doesNotContain("super-secret-2");
        assertThat(serializedChanges).doesNotContain("poll-secret-1");
        assertThat(serializedChanges).doesNotContain("poll-secret-2");

        WorkflowVersion v1 = WorkflowVersion.builder().version(1).build();
        WorkflowAuditLog published = service.recordPublished(def2, v1, "Initial launch");
        assertThat(published.getAction()).isEqualTo(WorkflowAuditAction.PUBLISHED);
        assertThat(published.getPublishedVersion()).isEqualTo(1);

        WorkflowAuditLog unpublished = service.recordUnpublished(def2, 1, "Maintenance");
        assertThat(unpublished.getAction()).isEqualTo(WorkflowAuditAction.UNPUBLISHED);

        def2.setPublishedVersion(2);
        WorkflowAuditLog restored = service.recordVersionRestored(def1, def2, 1, true, "Rollback");
        assertThat(restored.getAction()).isEqualTo(WorkflowAuditAction.VERSION_RESTORED);
        assertThat(restored.getRestoredFromVersion()).isEqualTo(1);

        WorkflowDefinition assignedDef = baseWorkflow("wf-1", "Order Sync v2", "sec", "tok");
        assignedDef.setIntegrationId("int-1");
        WorkflowAuditLog assigned = service.recordIntegrationAssigned(def2, assignedDef);
        assertThat(assigned.getAction()).isEqualTo(WorkflowAuditAction.INTEGRATION_ASSIGNED);

        WorkflowAuditLog removed = service.recordIntegrationRemoved(assignedDef, def2, "int-1");
        assertThat(removed.getAction()).isEqualTo(WorkflowAuditAction.INTEGRATION_REMOVED);

        WorkflowAuditLog deleted = service.recordDeleted(def2);
        assertThat(deleted.getAction()).isEqualTo(WorkflowAuditAction.DELETED);
    }

    @Test
    void resolveCurrentActor_backgroundThread_returnsNullFields() {
        AuthContext.clear();
        WorkflowAuditService.ActorInfo actor = service.resolveCurrentActor();
        assertThat(actor.userId()).isNull();
        assertThat(actor.email()).isNull();
    }

    @Test
    void getWorkflowAudits_crossOrgReturns404_deletedOwnOrgRetained() {
        WorkflowDefinition foreign = new WorkflowDefinition();
        foreign.setId("wf-foreign");
        foreign.setOrganizationId("org-other");
        when(workflowDefinitionRepository.findById("wf-foreign")).thenReturn(Optional.of(foreign));
        doThrow(new ResourceNotFoundException("Resource", "organization mismatch"))
                .when(organizationAccess).assertSameOrganization("org-other");

        assertThrows(ResourceNotFoundException.class,
                () -> service.getWorkflowAudits("wf-foreign", null, PageRequest.of(0, 20)));

        // Deleted workflow retained in WorkflowAuditLogs for own org
        when(workflowDefinitionRepository.findById("wf-deleted")).thenReturn(Optional.empty());
        when(auditLogRepository.existsByOrganizationIdAndWorkflowDefinitionId(ORG_ID, "wf-deleted"))
                .thenReturn(true);
        WorkflowAuditLog deletedEntry = WorkflowAuditLog.builder()
                .id("aud-1")
                .organizationId(ORG_ID)
                .workflowDefinitionId("wf-deleted")
                .action(WorkflowAuditAction.DELETED)
                .timestamp(Instant.now())
                .build();
        when(auditLogRepository.findByOrganizationIdAndWorkflowDefinitionIdOrderByTimestampDesc(
                eq(ORG_ID), eq("wf-deleted"), any()))
                .thenReturn(new PageImpl<>(List.of(deletedEntry)));

        Page<WorkflowAuditLogResponse> result = service.getWorkflowAudits("wf-deleted", null, PageRequest.of(0, 20));
        assertThat(result.getTotalElements()).isEqualTo(1);
        assertThat(result.getContent().get(0).getAction()).isEqualTo(WorkflowAuditAction.DELETED);
    }

    @Test
    void getOrganizationAudits_clampsOversizedPageTo100() {
        when(auditLogRepository.searchByOrganizationId(eq(ORG_ID), any(), any(), any(), any(), any(), any()))
                .thenReturn(Page.empty());

        service.getOrganizationAudits("wf-1", WorkflowAuditAction.PUBLISHED, "admin", null, null,
                PageRequest.of(0, 500));

        ArgumentCaptor<Pageable> pageableCaptor = ArgumentCaptor.forClass(Pageable.class);
        verify(auditLogRepository).searchByOrganizationId(
                eq(ORG_ID), eq("wf-1"), eq(WorkflowAuditAction.PUBLISHED), eq("admin"), any(), any(),
                pageableCaptor.capture());
        assertThat(pageableCaptor.getValue().getPageSize()).isEqualTo(100);
    }

    @Test
    void recordDraftUpdated_detectsSecretOnlyAndSensitiveHeaderOnlyRotationsWithoutLeakingValues() {
        WorkflowDefinition before = baseWorkflow("wf-1", "Order Sync", "old-inbound-secret", "Bearer old-poll-tok");
        before.getTrigger().getWebhook().setUnsubscribeHttp(PollHttpConfig.builder()
                .url("https://api.example.com/unsub")
                .headers(Map.of("X-Api-Key", "old-unsub-key"))
                .build());

        // 1. Inbound secret-only rotation
        WorkflowDefinition afterInboundOnly = baseWorkflow("wf-1", "Order Sync", "new-inbound-secret", "Bearer old-poll-tok");
        afterInboundOnly.getTrigger().getWebhook().setUnsubscribeHttp(PollHttpConfig.builder()
                .url("https://api.example.com/unsub")
                .headers(Map.of("X-Api-Key", "old-unsub-key"))
                .build());
        afterInboundOnly.setDraftVersion(2);

        WorkflowAuditLog inboundLog = service.recordDraftUpdated(before, afterInboundOnly);
        assertThat(inboundLog.getChanges()).hasSize(1);
        assertThat(inboundLog.getChanges().get(0).getField()).isEqualTo("trigger");
        assertThat(inboundLog.getChanges().get(0).getDetail()).contains("webhook inbound secret updated");
        assertThat(inboundLog.getChanges().toString())
                .doesNotContain("old-inbound-secret")
                .doesNotContain("new-inbound-secret");

        // 2. Poll HTTP sensitive header-only rotation
        WorkflowDefinition afterPollHeaderOnly = baseWorkflow("wf-1", "Order Sync", "old-inbound-secret", "Bearer new-poll-tok");
        afterPollHeaderOnly.getTrigger().getWebhook().setSubscribeHttp(PollHttpConfig.builder()
                .url("https://api.example.com/sub")
                .headers(Map.of("Authorization", "Bearer old-poll-tok"))
                .build());
        afterPollHeaderOnly.getTrigger().getWebhook().setUnsubscribeHttp(PollHttpConfig.builder()
                .url("https://api.example.com/unsub")
                .headers(Map.of("X-Api-Key", "old-unsub-key"))
                .build());
        afterPollHeaderOnly.setDraftVersion(3);

        WorkflowAuditLog pollHeaderLog = service.recordDraftUpdated(before, afterPollHeaderOnly);
        assertThat(pollHeaderLog.getChanges()).hasSize(1);
        assertThat(pollHeaderLog.getChanges().get(0).getDetail())
                .contains("sensitive HTTP header credentials updated");
        assertThat(pollHeaderLog.getChanges().toString())
                .doesNotContain("old-poll-tok")
                .doesNotContain("new-poll-tok");

        // 3. Unsubscribe HTTP sensitive header-only rotation
        WorkflowDefinition afterUnsubHeaderOnly = baseWorkflow("wf-1", "Order Sync", "old-inbound-secret", "Bearer old-poll-tok");
        afterUnsubHeaderOnly.getTrigger().getWebhook().setUnsubscribeHttp(PollHttpConfig.builder()
                .url("https://api.example.com/unsub")
                .headers(Map.of("X-Api-Key", "new-unsub-key"))
                .build());
        afterUnsubHeaderOnly.setDraftVersion(4);

        WorkflowAuditLog unsubHeaderLog = service.recordDraftUpdated(before, afterUnsubHeaderOnly);
        assertThat(unsubHeaderLog.getChanges()).hasSize(1);
        assertThat(unsubHeaderLog.getChanges().get(0).getDetail())
                .contains("sensitive HTTP header credentials updated");
        assertThat(unsubHeaderLog.getChanges().toString())
                .doesNotContain("old-unsub-key")
                .doesNotContain("new-unsub-key")
                .doesNotContain("X-Api-Key");

        // 4. Subscribe HTTP sensitive header-only rotation
        WorkflowDefinition afterSubHeaderOnly = baseWorkflow("wf-1", "Order Sync", "old-inbound-secret", "Bearer old-poll-tok");
        afterSubHeaderOnly.getTrigger().getWebhook().setSubscribeHttp(PollHttpConfig.builder()
                .url("https://api.example.com/sub")
                .headers(Map.of("Authorization", "Bearer new-sub-tok"))
                .build());
        afterSubHeaderOnly.getTrigger().getWebhook().setUnsubscribeHttp(PollHttpConfig.builder()
                .url("https://api.example.com/unsub")
                .headers(Map.of("X-Api-Key", "old-unsub-key"))
                .build());
        afterSubHeaderOnly.setDraftVersion(5);

        WorkflowAuditLog subHeaderLog = service.recordDraftUpdated(before, afterSubHeaderOnly);
        assertThat(subHeaderLog.getChanges()).hasSize(1);
        assertThat(subHeaderLog.getChanges().get(0).getDetail())
                .contains("sensitive HTTP header credentials updated");
        assertThat(subHeaderLog.getChanges().toString())
                .doesNotContain("new-sub-tok");

        // 5. Combined inbound secret + sensitive HTTP header rotation
        WorkflowDefinition afterBoth = baseWorkflow("wf-1", "Order Sync", "new-inbound-secret", "Bearer new-poll-tok");
        afterBoth.getTrigger().getWebhook().setUnsubscribeHttp(PollHttpConfig.builder()
                .url("https://api.example.com/unsub")
                .headers(Map.of("X-Api-Key", "old-unsub-key"))
                .build());
        afterBoth.setDraftVersion(6);

        WorkflowAuditLog bothLog = service.recordDraftUpdated(before, afterBoth);
        assertThat(bothLog.getChanges()).hasSize(1);
        assertThat(bothLog.getChanges().get(0).getDetail())
                .contains("webhook inbound secret and sensitive HTTP header credentials updated");
        assertThat(bothLog.getChanges().toString())
                .doesNotContain("new-inbound-secret")
                .doesNotContain("new-poll-tok");

        // 6. Unchanged preserved secrets produce zero diff
        WorkflowDefinition unchanged = baseWorkflow("wf-1", "Order Sync", "old-inbound-secret", "Bearer old-poll-tok");
        unchanged.getTrigger().getWebhook().setUnsubscribeHttp(PollHttpConfig.builder()
                .url("https://api.example.com/unsub")
                .headers(Map.of("X-Api-Key", "old-unsub-key"))
                .build());
        unchanged.setDraftVersion(7);

        WorkflowAuditLog unchangedLog = service.recordDraftUpdated(before, unchanged);
        assertThat(unchangedLog.getChanges()).isEmpty();
        assertThat(unchangedLog.getSummary()).contains("no structural changes");
    }

    @Test
    void getOrganizationAudits_andGetWorkflowAudits_rejectUnsupportedSortField() {
        assertThrows(ValidationException.class, () -> service.getOrganizationAudits(
                null, null, null, null, null,
                PageRequest.of(0, 20, Sort.by(Sort.Direction.DESC, "$where"))));

        WorkflowDefinition wf = WorkflowDefinition.builder().id("wf-1").organizationId(ORG_ID).build();
        when(workflowDefinitionRepository.findById("wf-1")).thenReturn(Optional.of(wf));
        assertThrows(ValidationException.class, () -> service.getWorkflowAudits(
                "wf-1", null, PageRequest.of(0, 20, Sort.by(Sort.Direction.DESC, "$where"))));
    }

    private WorkflowDefinition baseWorkflow(String id, String name, String webhookSecret, String pollAuth) {
        WorkflowDefinition def = new WorkflowDefinition();
        def.setId(id);
        def.setOrganizationId(ORG_ID);
        def.setName(name);
        def.setDraftVersion(1);
        def.setStatus(WorkflowStatus.DRAFT);
        def.setTasks(List.of(task("t1")));
        def.setTrigger(TriggerConfig.builder()
                .type(TriggerType.WEBHOOK)
                .webhook(WebhookConfig.builder()
                        .path("/hook")
                        .inbound(WebhookInboundConfig.builder()
                                .verificationMode(WebhookVerificationMode.HMAC_SHA256)
                                .headerName("X-Sig")
                                .secret(webhookSecret)
                                .build())
                        .subscribeHttp(PollHttpConfig.builder()
                                .url("https://api.example.com/sub")
                                .headers(Map.of("Authorization", pollAuth))
                                .build())
                        .build())
                .poll(PollConfig.builder()
                        .http(PollHttpConfig.builder()
                                .url("https://api.example.com/poll")
                                .headers(Map.of("Authorization", pollAuth))
                                .build())
                        .build())
                .build());
        return def;
    }

    private WorkflowTask task(String id) {
        WorkflowTask task = new WorkflowTask();
        task.setTaskId(id);
        task.setType(TaskType.HTTP_TASK);
        return task;
    }
}
