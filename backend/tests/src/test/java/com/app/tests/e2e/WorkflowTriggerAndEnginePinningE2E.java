package com.app.tests.e2e;

import com.app.common.constant.ExecutionProtocol;
import com.app.api.migration.DataMigrationStartupRunner;
import com.app.common.constant.ExecutionType;
import com.app.common.constant.TriggerRegistrationStatus;
import com.app.common.constant.WorkflowExecutionStatus;
import com.app.common.entity.TriggerRegistration;
import com.app.common.entity.Organization;
import com.app.common.entity.WorkflowVersion;
import com.app.persistence.repository.OrganizationRepository;
import java.util.HashMap;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowExecution;
import com.app.common.enums.WorkflowStatus;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.model.task.TaskType;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.task.parameters.DataTransformTaskParameters;
import com.app.common.model.task.parameters.TransformOperation;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookConfig;
import com.app.common.model.trigger.WebhookInboundConfig;
import com.app.common.model.trigger.WebhookVerificationMode;
import com.app.core.service.PinnedWorkflowDefinitionResolver;
import com.app.core.service.WorkflowEngine;
import com.app.persistence.entity.FormRegistrationEntity;
import com.app.persistence.repository.FormRegistrationRepository;
import com.app.persistence.repository.TriggerRegistrationRepository;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowExecutionRepository;
import com.app.persistence.repository.WorkflowVersionRepository;
import com.app.tests.e2e.support.E2eApiClient;
import com.app.tests.e2e.support.E2eResponse;
import com.app.tests.e2e.support.E2eTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Opaque-box Backend E2E Suite covering:
 * <ul>
 *   <li>F5: {@code WorkflowExecution.workflowVersion} &amp; {@code WorkflowEngine} / {@code HumanTaskExecutor} pinning</li>
 *   <li>F8: Version-aware trigger sync &amp; runtime execution (Webhook, Form PROD vs TEST, Schedule, MCP, Retry, Legacy Migration)</li>
 * </ul>
 */
class WorkflowTriggerAndEnginePinningE2E extends E2eTestBase {

    // =========================================================================
    // F5 — Tier 1 (Happy Path, >= 5)
    // =========================================================================

    @Test
    @DisplayName("Unsigned webhook preference and historical published NONE cannot authorize execution")
    void unsignedWebhookIsDeniedWithoutErasingHistoricalPreferenceOrRegistration() {
        // The historical unsafe document is deliberately constructed only in
        // the isolated in-process fixture, never in a live deployment.
        if (isLiveMode()) return;
        signInAsOrgAdmin(client);
        E2eResponse enable = client.put("/rest/settings/org-webhooks", Map.of("allowOpenWebhooks", true));
        assertEquals(400, enable.status(), enable.body());
        E2eResponse rejectedDraft = client.post("/rest/workflows", webhookWorkflowPayload(
                "Unsigned rejected", List.of(dataTransformTask("t1", "unused")), "NONE", null));
        assertEquals(400, rejectedDraft.status(), rejectedDraft.body());

        String wfId = createWorkflow(client, webhookWorkflowPayload("Historical unsafe fixture",
                List.of(dataTransformTask("t1", "never-run")), "HMAC_SHA256", "fixture-verified-secret"));
        assertTrue(publishWorkflow(client, wfId, "fixture published").is2xx());
        String callbackPath = extractWebhookCallbackPath(client, wfId);

        // Simulate already-stored legacy NONE and explicit preference. New
        // authoring cannot create this state, so use in-process repo fixtures.
        OrganizationRepository orgRepo = bean(OrganizationRepository.class);
        Organization org = orgRepo.findById("demo-org").orElseThrow();
        Map<String, Object> settings = org.getSettings() == null ? new HashMap<>() : new HashMap<>(org.getSettings());
        settings.put("webhooks", Map.of("allowOpenWebhooks", true));
        org.setSettings(settings);
        orgRepo.save(org);
        WorkflowVersionRepository versions = bean(WorkflowVersionRepository.class);
        WorkflowVersion snapshot = versions.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("demo-org", wfId, 1)
                .orElseThrow();
        var inbound = snapshot.getTrigger().getWebhook().getInbound();
        inbound.setVerificationMode(WebhookVerificationMode.NONE);
        inbound.setOpenAcceptedBy("historical-actor");
        inbound.setOpenAcceptedAt(Instant.now());
        versions.save(snapshot);

        E2eResponse policy = client.get("/rest/settings/org-webhooks");
        assertTrue(policy.is2xx(), policy.body());
        assertTrue(policy.path("configuredAllowOpenWebhooks").asBoolean());
        assertFalse(policy.path("allowOpenWebhooks").asBoolean());
        assertFalse(policy.path("openWebhooksAvailable").asBoolean());

        TriggerRegistrationRepository registrations = bean(TriggerRegistrationRepository.class);
        TriggerRegistration before = registrations.findByWorkflowDefinitionId(wfId).orElseThrow();
        WorkflowExecutionRepository executions = bean(WorkflowExecutionRepository.class);
        long priorRuns = executions.findAll().stream().filter(run -> wfId.equals(run.getWorkflowDefinitionId())).count();
        E2eResponse denied = client.raw("POST", callbackPath, "{\"private\":\"synthetic\"}", Map.of(), Map.of(), false);
        assertEquals(404, denied.status(), denied.body());
        assertEquals("Webhook not found", denied.str("message"));
        assertEquals("no-store", denied.header("Cache-Control"));
        assertEquals(priorRuns, executions.findAll().stream().filter(run -> wfId.equals(run.getWorkflowDefinitionId())).count());
        TriggerRegistration after = registrations.findByWorkflowDefinitionId(wfId).orElseThrow();
        assertEquals(TriggerRegistrationStatus.ACTIVE, after.getStatus());
        assertEquals(before.getCallbackTokenHash(), after.getCallbackTokenHash());
        assertEquals(before.getVerificationFailureCount(), after.getVerificationFailureCount());
        assertEquals(before.getLastInboundAt(), after.getLastInboundAt());
        assertEquals(WebhookVerificationMode.NONE, versions.findByOrganizationIdAndWorkflowDefinitionIdAndVersion(
                "demo-org", wfId, 1).orElseThrow().getTrigger().getWebhook().getInbound().getVerificationMode());
    }

    @Test
    @DisplayName("F5 Tier1: Live webhook execution pins workflowVersion=1 on WorkflowExecution")
    void f5_tier1_liveExecutionPinsPublishedWorkflowVersionAndStoresOnExecution() {
        signInAsOrgAdmin(client);
        String secret = "wh-secret-pin-1";
        String wfId = createWorkflow(client, webhookWorkflowPayload(
                "WF-Pin-Webhook",
                List.of(dataTransformTask("t1", "v1-pinned")),
                "HMAC_SHA256",
                secret));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        String callbackPath = extractWebhookCallbackPath(client, wfId);
        String body = "{\"event\":\"ping\"}";
        E2eResponse inbound = client.raw("POST", callbackPath, body,
                Map.of("X-Webhook-Signature", computeHmacSha256Hex(secret, body)), Map.of(), false);
        assertEquals(200, inbound.status(), inbound.body());

        pollUntil(Duration.ofSeconds(5), "execution recorded for webhook", () -> {
            E2eResponse execs = client.get("/rest/executions?page=0&size=20");
            return execs.is2xx() && execs.path("content").size() >= 1;
        });

        E2eResponse history = client.get("/rest/executions?page=0&size=20");
        assertEquals(200, history.status(), history.body());
        JsonNode historyRow = history.path("content").get(0);
        assertHistoryProjection(historyRow);
        String execId = historyRow.path("id").asText();
        E2eResponse settled = awaitExecutionTerminalOrPaused(client, execId, Duration.ofSeconds(5));
        assertEquals("COMPLETED", settled.str("status"));
        assertEquals(1, settled.intVal("workflowVersion"));
        assertEquals("v1-pinned", settled.str("taskOutputs.t1.result"));
    }

    @Test
    @DisplayName("F5 Tier1: Pinned execution executes v1 snapshot even after draft is edited to incompatible v2")
    void f5_tier1_pinnedExecutionRunsV1LogicEvenAfterDraftIsEditedToV2() {
        if (isLiveMode()) {
            return;
        }
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-PinnedEngine",
                List.of(dataTransformTask("t1", "v1-result"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        // Edit draft to totally different value (and unpublished)
        assertTrue(client.put("/rest/workflows/" + wfId, manualWorkflowPayload("WF-PinnedEngine-DraftV2",
                List.of(dataTransformTask("t1", "v2-draft-result")))).is2xx());

        WorkflowExecutionRepository execRepo = bean(WorkflowExecutionRepository.class);
        WorkflowEngine engine = bean(WorkflowEngine.class);

        WorkflowExecution exec = new WorkflowExecution();
        exec.setExecutionProtocol(ExecutionProtocol.LEGACY_V1);
        exec.setOrganizationId("demo-org");
        exec.setWorkflowId(wfId);
        exec.setWorkflowDefinitionId(wfId);
        exec.setWorkflowVersion(1);
        exec.setExecutionType(ExecutionType.ASYNC);
        exec.setStatus(WorkflowExecutionStatus.QUEUED);
        exec.setStartTime(Instant.now());
        exec = execRepo.save(exec);

        engine.processExecution(exec.getId());
        E2eResponse settled = awaitExecutionTerminalOrPaused(client, exec.getId(), Duration.ofSeconds(5));

        assertEquals("COMPLETED", settled.str("status"));
        assertEquals(1, settled.intVal("workflowVersion"));
        assertEquals("v1-result", settled.str("taskOutputs.t1.result"));
    }

    @Test
    @DisplayName("F5 Tier1: HUMAN_TASK pause on v1 and resume after v2 publish continues using pinned v1 routing")
    void f5_tier1_humanTaskPauseAndResumeContinuesWithPinnedV1AfterV2Publish() {
        if (isLiveMode()) {
            return;
        }
        signInAsOrgAdmin(client);
        // v1: human_1 -> approved -> v1_done
        List<Map<String, Object>> v1Tasks = List.of(
                humanApprovalTask("human_1", "Approve v1", "v1_done", null),
                dataTransformTask("v1_done", "routed-v1-branch"));
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-HumanPin", v1Tasks));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        WorkflowExecutionRepository execRepo = bean(WorkflowExecutionRepository.class);
        WorkflowEngine engine = bean(WorkflowEngine.class);
        WorkflowExecution exec = new WorkflowExecution();
        exec.setExecutionProtocol(ExecutionProtocol.LEGACY_V1);
        exec.setOrganizationId("demo-org");
        exec.setWorkflowId(wfId);
        exec.setWorkflowDefinitionId(wfId);
        exec.setWorkflowVersion(1);
        exec.setExecutionType(ExecutionType.ASYNC);
        exec.setStatus(WorkflowExecutionStatus.QUEUED);
        exec.setStartTime(Instant.now());
        exec = execRepo.save(exec);

        engine.processExecution(exec.getId());
        E2eResponse paused = awaitExecutionTerminalOrPaused(client, exec.getId(), Duration.ofSeconds(5));
        assertEquals("PAUSED", paused.str("status"));
        assertEquals("human_1", paused.str("currentTaskId"));

        // Now upgrade draft AND publish v2 with completely different routing (v2_done, removing v1_done!)
        List<Map<String, Object>> v2Tasks = List.of(
                humanApprovalTask("human_1", "Approve v2", "v2_done", null),
                dataTransformTask("v2_done", "routed-v2-branch"));
        assertTrue(client.put("/rest/workflows/" + wfId, manualWorkflowPayload("WF-HumanPin-v2", v2Tasks)).is2xx());
        assertTrue(publishWorkflow(client, wfId, "v2").is2xx());

        // Respond to paused human task on v1 execution
        E2eResponse taskList = client.get("/rest/executions/" + exec.getId() + "/tasks");
        assertEquals(200, taskList.status());
        String humanTaskExecId = taskList.str("[0].id");

        String realActor = client.get("/rest/auth/me").str("userId");
        String responsePath = "/rest/executions/" + exec.getId() + "/tasks/" + humanTaskExecId + "/respond";
        E2eResponse unsupported = client.post(responsePath,
                Map.of("actionId", "approve", "formData", Map.of("secret", "do-not-persist")));
        assertEquals(400, unsupported.status(), unsupported.body());
        assertEquals("PAUSED", client.get("/rest/executions/" + exec.getId()).str("status"));
        E2eResponse oversized = client.post(responsePath, Map.of("actionId", "a".repeat(5000)));
        assertEquals(413, oversized.status(), oversized.body());
        assertEquals("PAUSED", client.get("/rest/executions/" + exec.getId()).str("status"));
        E2eResponse respond = client.post(responsePath,
                Map.of("actionId", "approve", "respondedBy", "forged@example.com"));
        assertEquals(200, respond.status(), respond.body());
        assertEquals(realActor, respond.str("respondedBy"));
        assertTrue(respond.isNullOrMissing("executionData"));
        assertTrue(respond.isNullOrMissing("errorMessage"));
        assertTrue(respond.isNullOrMissing("formData"));

        E2eResponse completed = awaitExecutionTerminalOrPaused(client, exec.getId(), Duration.ofSeconds(5));
        assertEquals("COMPLETED", completed.str("status"));
        assertEquals(1, completed.intVal("workflowVersion"));
        assertEquals("routed-v1-branch", completed.str("taskOutputs.v1_done.result"));
        assertTrue(completed.isNullOrMissing("taskOutputs.v2_done"));
    }

    @Test
    @DisplayName("F5 Tier1: WAIT task continuation preserves pinned workflowVersion context after draft upgrade")
    void f5_tier1_waitTaskContinuationPreservesPinnedVersionContext() {
        if (isLiveMode()) {
            return;
        }
        signInAsOrgAdmin(client);
        List<Map<String, Object>> v1Tasks = List.of(
                waitTask("wait_1", 1000L, "after_wait_v1"),
                dataTransformTask("after_wait_v1", "wait-pinned-v1"));
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-WaitPin", v1Tasks));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        WorkflowExecutionRepository execRepo = bean(WorkflowExecutionRepository.class);
        WorkflowEngine engine = bean(WorkflowEngine.class);
        WorkflowExecution exec = new WorkflowExecution();
        exec.setExecutionProtocol(ExecutionProtocol.LEGACY_V1);
        exec.setOrganizationId("demo-org");
        exec.setWorkflowId(wfId);
        exec.setWorkflowDefinitionId(wfId);
        exec.setWorkflowVersion(1);
        exec.setExecutionType(ExecutionType.ASYNC);
        exec.setStatus(WorkflowExecutionStatus.QUEUED);
        exec.setStartTime(Instant.now());
        WorkflowExecution savedExec = execRepo.save(exec);
        String execId = savedExec.getId();

        engine.processExecution(execId);
        E2eResponse paused = awaitExecutionTerminalOrPaused(client, execId, Duration.ofSeconds(5));
        assertEquals("PAUSED", paused.str("status"));

        // Edit & publish v2 while WAIT is delayed
        List<Map<String, Object>> v2Tasks = List.of(
                waitTask("wait_1", 1000L, "after_wait_v2"),
                dataTransformTask("after_wait_v2", "wait-pinned-v2"));
        assertTrue(client.put("/rest/workflows/" + wfId, manualWorkflowPayload("WF-WaitPin-v2", v2Tasks)).is2xx());
        assertTrue(publishWorkflow(client, wfId, "v2").is2xx());

        // Wait for delayed dispatcher to resume and complete using v1
        pollUntil(Duration.ofSeconds(5), "WAIT execution completes on pinned v1", () -> {
            E2eResponse check = client.get("/rest/executions/" + execId);
            return check.is2xx() && "COMPLETED".equals(check.str("status"));
        });

        E2eResponse completed = client.get("/rest/executions/" + execId);
        assertEquals("wait-pinned-v1", completed.str("taskOutputs.after_wait_v1.result"));
        assertEquals(1, completed.intVal("workflowVersion"));
    }

    @Test
    @DisplayName("F5 Tier1: Manual draft execution with workflowVersion=null executes current Draft definition")
    void f5_tier1_manualDraftExecutionWithNullWorkflowVersionUsesLatestDraft() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-DraftRun",
                List.of(dataTransformTask("t1", "v1-pub"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        assertTrue(client.put("/rest/workflows/" + wfId, manualWorkflowPayload("WF-DraftRun-Edited",
                List.of(dataTransformTask("t1", "draft-v2-val")))).is2xx());

        E2eResponse trigger = client.post("/rest/executions/" + wfId + "?executionType=SYNC", Map.of());
        assertEquals(200, trigger.status(), trigger.body());
        assertTrue(trigger.isNullOrMissing("workflowVersion"));
        assertEquals("COMPLETED", trigger.str("status"));
        assertEquals("draft-v2-val", trigger.str("taskOutputs.t1.result"));
    }

    // =========================================================================
    // F5 — Tier 2 (Boundary / Negative / Security, >= 5)
    // =========================================================================

    @Test
    @DisplayName("F5 Tier2: Execution referencing non-existent pinned workflowVersion fails cleanly")
    void f5_tier2_executionWithMissingPinnedVersionFailsCleanly() {
        if (isLiveMode()) {
            return;
        }
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-MissingPin",
                List.of(dataTransformTask("t1", "v1"))));

        WorkflowExecutionRepository execRepo = bean(WorkflowExecutionRepository.class);
        WorkflowEngine engine = bean(WorkflowEngine.class);
        WorkflowExecution exec = new WorkflowExecution();
        exec.setExecutionProtocol(ExecutionProtocol.LEGACY_V1);
        exec.setOrganizationId("demo-org");
        exec.setWorkflowId(wfId);
        exec.setWorkflowDefinitionId(wfId);
        exec.setWorkflowVersion(99);
        exec.setExecutionType(ExecutionType.ASYNC);
        exec.setStatus(WorkflowExecutionStatus.QUEUED);
        exec.setStartTime(Instant.now());
        WorkflowExecution saved = execRepo.save(exec);

        assertThrows(ResourceNotFoundException.class, () -> engine.processExecution(saved.getId()));
    }

    @Test
    @DisplayName("F5 Tier2: Responding with invalid actionId to HUMAN_TASK returns 400 and leaves execution PAUSED")
    void f5_tier2_humanTaskInvalidActionResponseRejected400WhileStayingPaused() {
        if (isLiveMode()) {
            return;
        }
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-BadHumanResp",
                List.of(humanApprovalTask("human_1", "Approve", null, null))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        E2eResponse run = client.post("/rest/executions/" + wfId + "?executionType=ASYNC", Map.of());
        assertEquals(202, run.status());
        String execId = run.str("id");
        E2eResponse paused = awaitExecutionTerminalOrPaused(client, execId, Duration.ofSeconds(5));
        assertEquals("PAUSED", paused.str("status"));

        String taskExecId = client.get("/rest/executions/" + execId + "/tasks").str("[0].id");
        E2eResponse badResp = client.post("/rest/executions/" + execId + "/tasks/" + taskExecId + "/respond",
                Map.of("actionId", "non-existent-action", "respondedBy", "orgadmin@workflow.local"));
        assertEquals(400, badResp.status(), badResp.body());

        assertEquals("PAUSED", client.get("/rest/executions/" + execId).str("status"));
    }

    @Test
    @DisplayName("F5 Tier2: Cross-org GET /executions/{id} and /executions/{id}/tasks return 404")
    void f5_tier2_crossOrgExecutionGetAndTasksReturn404() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-ExecIso",
                List.of(dataTransformTask("t1", "secret"))));
        E2eResponse run = client.post("/rest/executions/" + wfId + "?executionType=SYNC", Map.of());
        assertEquals(200, run.status());
        String execId = run.str("id");

        E2eApiClient orgBClient = client.newSession();
        signInAsPlatformAdmin(orgBClient);
        createIsolatedOrgAndSwitch(orgBClient, "Org B Exec Iso");

        assertEquals(404, orgBClient.get("/rest/executions/" + execId).status());
        assertEquals(404, orgBClient.get("/rest/executions/" + execId + "/tasks").status());
    }

    @Test
    @DisplayName("F5 Tier2: Unauthenticated HUMAN_TASK respond returns 401")
    void f5_tier2_unauthenticatedHumanTaskRespondRejected401() {
        E2eApiClient anon = client.newSession();
        E2eResponse res = anon.post("/rest/executions/exec-1/tasks/task-1/respond",
                Map.of("actionId", "approve"));
        assertEquals(401, res.status());
    }

    @Test
    @DisplayName("F5 Tier2: PinnedWorkflowDefinitionResolver enforces organizationId when resolving pinned version")
    void f5_tier2_pinnedWorkflowDefinitionResolverThrows404ForCrossOrgVersion() {
        if (isLiveMode()) {
            return;
        }
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-ResolverIso",
                List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        PinnedWorkflowDefinitionResolver resolver = bean(PinnedWorkflowDefinitionResolver.class);
        WorkflowExecution spoofedOrgExec = new WorkflowExecution();
        spoofedOrgExec.setOrganizationId("foreign-org");
        spoofedOrgExec.setWorkflowDefinitionId(wfId);
        spoofedOrgExec.setWorkflowVersion(1);

        assertThrows(ResourceNotFoundException.class, () -> resolver.resolveForExecution(spoofedOrgExec));
    }

    // =========================================================================
    // F8 — Tier 1 (Happy Path, >= 5)
    // =========================================================================

    @Test
    @DisplayName("F8 Tier1: Draft save of WEBHOOK workflow does not activate live webhook registration")
    void f8_tier1_draftSaveOfWebhookWorkflowDoesNotActivateLiveWebhookTrigger() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, webhookWorkflowPayload(
                "WF-DraftWebhook",
                List.of(dataTransformTask("t1", "draft")),
                "HMAC_SHA256",
                "secret-1"));

        E2eResponse state = client.get("/rest/workflows/" + wfId + "/trigger/webhook/state");
        assertTrue(state.status() == 404 || !"ACTIVE".equals(state.str("status")),
                "Draft save must not activate live webhook registration: " + state.body());
    }

    @Test
    @DisplayName("F8 Tier1: Publishing activates webhook registration and inbound POST runs pinned published version")
    void f8_tier1_publishActivatesWebhookAndInboundPostExecutesPinnedVersion() {
        signInAsOrgAdmin(client);
        String secret = "wh-secret-live";
        String wfId = createWorkflow(client, webhookWorkflowPayload(
                "WF-LiveWebhook",
                List.of(dataTransformTask("t1", "live-v1")),
                "HMAC_SHA256",
                secret));
        assertTrue(publishWorkflow(client, wfId, "publish webhook").is2xx());

        E2eResponse state = client.get("/rest/workflows/" + wfId + "/trigger/webhook/state");
        assertEquals(200, state.status(), state.body());
        assertEquals("ACTIVE", state.str("status"));

        // Edit draft to v2 without publishing
        assertTrue(client.put("/rest/workflows/" + wfId, webhookWorkflowPayload(
                "WF-LiveWebhook-DraftV2",
                List.of(dataTransformTask("t1", "unpublished-v2")),
                "HMAC_SHA256",
                secret)).is2xx());

        String callbackPath = extractWebhookCallbackPath(client, wfId);
        String body = "{\"event\":\"order.created\"}";
        E2eResponse inbound = client.raw("POST", callbackPath, body,
                Map.of("X-Webhook-Signature", computeHmacSha256Hex(secret, body)), Map.of(), false);
        assertEquals(200, inbound.status(), inbound.body());

        pollUntil(Duration.ofSeconds(5), "webhook execution completes with v1", () -> {
            E2eResponse execs = client.get("/rest/executions?page=0&size=10");
            return execs.is2xx() && execs.path("content").size() >= 1
                    && "COMPLETED".equals(execs.str("content[0].status"));
        });

        E2eResponse exec = client.get("/rest/executions?page=0&size=10");
        assertEquals(1, exec.intVal("content[0].workflowVersion"));
        assertEquals(200, exec.status(), exec.body());
        assertEquals("live-v1", historyDetail(exec.path("content").get(0)).str("taskOutputs.t1.result"));
    }

    @Test
    @DisplayName("F8 Tier1: Unpublish deactivates live webhook and PROD form registrations")
    void f8_tier1_unpublishDeactivatesLiveWebhookAndFormProdRegistrations() {
        signInAsOrgAdmin(client);
        String whWfId = createWorkflow(client, webhookWorkflowPayload(
                "WF-UnpubWH",
                List.of(dataTransformTask("t1", "v1")),
                "HMAC_SHA256",
                "sec"));
        assertTrue(publishWorkflow(client, whWfId, "go live").is2xx());
        String callbackPath = extractWebhookCallbackPath(client, whWfId);
        assertTrue(unpublishWorkflow(client, whWfId, "pause").is2xx());

        E2eResponse afterUnpub = client.raw("POST", callbackPath, "{\"ok\":true}",
                Map.of("X-Webhook-Signature", computeHmacSha256Hex("sec", "{\"ok\":true}")), Map.of(), false);
        assertTrue(afterUnpub.status() >= 400, "Disabled webhook must reject inbound POST, got " + afterUnpub.status());

        String slug = "intake-unpub-test";
        String formWfId = createWorkflow(client, formWorkflowPayload(
                "WF-UnpubForm",
                slug,
                true,
                List.of(dataTransformTask("t1", "form-v1"))));
        assertTrue(publishWorkflow(client, formWfId, "go live").is2xx());
        assertEquals(200, client.get("/rest/forms/public/" + slug).status());

        assertTrue(unpublishWorkflow(client, formWfId, "take down").is2xx());
        assertEquals(404, client.get("/rest/forms/public/" + slug).status());
    }

    @Test
    @DisplayName("F8 Tier1: Form PROD executes published v1 while Form TEST and test-node execute dirty Draft v2")
    void f8_tier1_formProdExecutesPublishedVersionWhileFormTestAndTestNodeExecuteDraft() {
        signInAsOrgAdmin(client);
        String slug = "intake-dual-env";
        String wfId = createWorkflow(client, formWorkflowPayload(
                "WF-DualForm",
                slug,
                true,
                List.of(dataTransformTask("t1", "published-v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        // Edit draft without publishing
        Map<String, Object> dirtyDraft = formWorkflowPayload(
                "WF-DualForm-Dirty",
                slug,
                true,
                List.of(dataTransformTask("t1", "dirty-draft-v2")));
        assertTrue(client.put("/rest/workflows/" + wfId, dirtyDraft).is2xx());

        // 1. PROD form submission runs pinned v1
        E2eResponse prodSubmit = client.raw("POST", "/rest/forms/public/" + slug + "/submit",
                Map.of("answers", Map.of("customerName", "Alice")), Map.of(), Map.of(), false);
        assertEquals(200, prodSubmit.status(), prodSubmit.body());

        // 2. TEST form submission requires an authenticated current organization member.
        // An anonymous attempt must not create a run; the signed-in client sends its
        // normal session cookie and trusted Origin on the actual TEST route.
        E2eResponse deniedTest = client.raw("POST", "/rest/forms/public/test/" + slug + "/submit",
                Map.of("answers", Map.of("customerName", "Anonymous")), Map.of(), Map.of(), false);
        assertEquals(401, deniedTest.status(), deniedTest.body());
        E2eResponse testSubmit = client.post("/rest/forms/public/test/" + slug + "/submit",
                Map.of("answers", Map.of("customerName", "Bob")));
        assertEquals(200, testSubmit.status(), testSubmit.body());

        // 3. Studio test-node runs Draft
        E2eResponse testNode = client.post("/rest/workflows/test-node", Map.of(
                "targetTaskId", "t1",
                "draftDefinition", dirtyDraft));
        assertEquals(200, testNode.status(), testNode.body());
        assertEquals("dirty-draft-v2", testNode.str("targetResult.result"));

        E2eResponse execs = client.get("/rest/executions?page=0&size=10");
        assertEquals(200, execs.status());
        JsonNode content = execs.path("content");
        assertEquals(2, content.size());

        boolean sawPinnedV1 = false;
        boolean sawDraftNull = false;
        for (JsonNode ex : content) {
            E2eResponse detail = historyDetail(ex);
            if (ex.path("workflowVersion").isInt() && ex.path("workflowVersion").asInt() == 1) {
                assertEquals("published-v1", detail.str("taskOutputs.t1.result"));
                sawPinnedV1 = true;
            } else if (ex.path("workflowVersion").isNull()) {
                assertEquals("dirty-draft-v2", detail.str("taskOutputs.t1.result"));
                sawDraftNull = true;
            }
        }
        assertTrue(sawPinnedV1, "Expected PROD form execution pinned to v1");
        assertTrue(sawDraftNull, "Expected TEST form execution with workflowVersion=null running draft");
    }

    @Test
    @DisplayName("F8 Tier1: Publish activates SCHEDULE and MCP trigger registrations while draft save does not")
    void f8_tier1_publishActivatesScheduleAndMcpTriggerRegistrations() {
        signInAsOrgAdmin(client);
        String schedWfId = createWorkflow(client, scheduleWorkflowPayload(
                "WF-Sched", "0 0/15 * * * *", List.of(dataTransformTask("t1", "sched"))));
        String mcpWfId = createWorkflow(client, mcpWorkflowPayload(
                "WF-McpSync", "demo_tool_sync", "t1", List.of(dataTransformTask("t1", "mcp"))));

        if (!isLiveMode()) {
            TriggerRegistrationRepository regRepo = bean(TriggerRegistrationRepository.class);
            assertTrue(regRepo.findByWorkflowDefinitionId(mcpWfId).isEmpty(),
                    "Draft MCP workflow must not create live registration");
        }

        assertEquals(200, publishWorkflow(client, schedWfId, "activate schedule").status());
        assertEquals(200, publishWorkflow(client, mcpWfId, "activate mcp").status());

        if (!isLiveMode()) {
            TriggerRegistrationRepository regRepo = bean(TriggerRegistrationRepository.class);
            TriggerRegistration mcpReg = regRepo.findByWorkflowDefinitionId(mcpWfId).orElseThrow();
            assertEquals(TriggerRegistrationStatus.ACTIVE, mcpReg.getStatus());
            assertEquals("demo_tool_sync", mcpReg.getMcpToolName());
        }
    }

    // =========================================================================
    // F8 — Tier 2 (Boundary / Negative / Security, >= 5)
    // =========================================================================

    @Test
    @DisplayName("F8 Tier2: Changing trigger type from WEBHOOK to MANUAL on publish deactivates old WEBHOOK registration")
    void f8_tier2_triggerTypeChangeOnPublishDeactivatesPreviousWebhookRegistration() {
        signInAsOrgAdmin(client);
        String secret = "wh-type-change";
        String wfId = createWorkflow(client, webhookWorkflowPayload(
                "WF-TypeChangeWH", List.of(dataTransformTask("t1", "v1")), "HMAC_SHA256", secret));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());
        String callbackPath = extractWebhookCallbackPath(client, wfId);

        // Edit draft to MANUAL and publish v2
        assertTrue(client.put("/rest/workflows/" + wfId, manualWorkflowPayload(
                "WF-TypeChangeWH-Manual", List.of(dataTransformTask("t1", "v2")))).is2xx());
        // Before publishing v2, v1 webhook is still live
        String body = "{\"ev\":1}";
        assertEquals(200, client.raw("POST", callbackPath, body,
                Map.of("X-Webhook-Signature", computeHmacSha256Hex(secret, body)), Map.of(), false).status());

        // Publish v2 -> old webhook registration must be deactivated!
        assertTrue(publishWorkflow(client, wfId, "switch to manual").is2xx());
        E2eResponse afterSwitch = client.raw("POST", callbackPath, body,
                Map.of("X-Webhook-Signature", computeHmacSha256Hex(secret, body)), Map.of(), false);
        assertTrue(afterSwitch.status() >= 400, "Old webhook registration must be deactivated after publishing MANUAL");
    }

    @Test
    @DisplayName("F8 Tier2: Changing trigger type from MCP to MANUAL on publish deactivates old MCP registration")
    void f8_tier2_triggerTypeChangeOnPublishDeactivatesPreviousMcpRegistration() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, mcpWorkflowPayload(
                "WF-TypeChangeMCP", "old_mcp_tool", "t1", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        assertTrue(client.put("/rest/workflows/" + wfId, manualWorkflowPayload(
                "WF-TypeChangeMCP-Manual", List.of(dataTransformTask("t1", "v2")))).is2xx());
        assertTrue(publishWorkflow(client, wfId, "v2").is2xx());

        if (!isLiveMode()) {
            TriggerRegistrationRepository regRepo = bean(TriggerRegistrationRepository.class);
            TriggerRegistration reg = regRepo.findByWorkflowDefinitionId(wfId).orElseThrow();
            assertEquals(TriggerRegistrationStatus.DISABLED, reg.getStatus());
            assertNull(reg.getMcpToolName());
        }
    }

    @Test
    @DisplayName("F8 Tier2: Inbound webhook call to never-published workflow is rejected")
    void f8_tier2_inboundWebhookCallToUnpublishedWorkflowRejected() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, webhookWorkflowPayload(
                "WF-NeverPubWH", List.of(dataTransformTask("t1", "v1")), "HMAC_SHA256", "sec"));

        E2eResponse state = client.get("/rest/workflows/" + wfId + "/trigger/webhook/state");
        assertTrue(state.status() == 404 || !"ACTIVE".equals(state.str("status")),
                "Unpublished webhook workflow must not have ACTIVE webhook state: " + state.body());

        String webhookUrl = state.is2xx() ? state.str("webhookUrl") : null;
        if (webhookUrl != null && webhookUrl.contains("/rest/webhook-events/")) {
            String callbackPath = webhookUrl.substring(webhookUrl.indexOf("/rest/webhook-events/"));
            String body = "{\"x\":1}";
            E2eResponse inbound = client.raw("POST", callbackPath, body,
                    Map.of("X-Webhook-Signature", computeHmacSha256Hex("sec", body)), Map.of(), false);
            assertTrue(inbound.status() >= 400,
                    "Expected rejection for unpublished webhook callback URL, got " + inbound.status());
        }

        if (!isLiveMode()) {
            TriggerRegistrationRepository regRepo = bean(TriggerRegistrationRepository.class);
            Optional<TriggerRegistration> reg = regRepo.findByWorkflowDefinitionId(wfId);
            assertTrue(reg.isEmpty() || reg.get().getStatus() != TriggerRegistrationStatus.ACTIVE,
                    "Unpublished workflow must not have an ACTIVE TriggerRegistration");
        }
    }

    @Test
    @DisplayName("F8 Tier2: Unpublish rejects public PROD form submission while TEST form draft remains available")
    void f8_tier2_publicFormProdSubmissionRejectedAfterUnpublishWhileTestStillWorks() {
        signInAsOrgAdmin(client);
        String slug = "intake-prod-vs-test";
        String wfId = createWorkflow(client, formWorkflowPayload(
                "WF-FormUnpubSplit", slug, true, List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());
        assertTrue(unpublishWorkflow(client, wfId, "pause prod").is2xx());

        E2eResponse prodGet = client.get("/rest/forms/public/" + slug);
        assertEquals(404, prodGet.status());

        if (!isLiveMode()) {
            FormRegistrationRepository formRepo = bean(FormRegistrationRepository.class);
            List<FormRegistrationEntity> regs = formRepo.findByWorkflowDefinitionId(wfId);
            for (FormRegistrationEntity reg : regs) {
                if ("PROD".equals(reg.getEnvironment().name())) {
                    assertFalse(reg.isActive(), "PROD form registration must be inactive after unpublish");
                }
            }
        }
    }

    @Test
    @DisplayName("F8 Tier2: Retry failed executions on Integration preserves workflowVersion, and legacy migration is idempotent")
    void f8_tier2_retryFailedExecutionOnIntegrationPreservesWorkflowVersionAndLegacyStartupMigrationIdempotent() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload(
                "WF-RetryPin", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        // Edit & publish v2 so retry must target failed v1, NOT v2
        assertTrue(client.put("/rest/workflows/" + wfId, manualWorkflowPayload(
                "WF-RetryPin-v2", List.of(dataTransformTask("t1", "v2")))).is2xx());
        assertTrue(publishWorkflow(client, wfId, "v2").is2xx());

        String connectorId = firstConnectorId(client);
        String intId = client.post("/rest/integrations", Map.of(
                "name", "Retry Int", "sourceConnectorId", connectorId, "destinationConnectorId", connectorId)).str("id");
        assertEquals(200, client.post("/rest/integrations/" + intId + "/use-cases", Map.of(
                "workflowId", wfId, "useCaseTitle", "Retry UC")).status());

        if (!isLiveMode()) {
            WorkflowExecutionRepository execRepo = bean(WorkflowExecutionRepository.class);
            WorkflowExecution failedV1 = new WorkflowExecution();
            failedV1.setOrganizationId("demo-org");
            failedV1.setWorkflowId(wfId);
            failedV1.setWorkflowDefinitionId(wfId);
            failedV1.setWorkflowVersion(1);
            failedV1.setExecutionType(ExecutionType.ASYNC);
            failedV1.setStatus(WorkflowExecutionStatus.FAILED);
            failedV1.setStartTime(Instant.now());
            execRepo.save(failedV1);

            E2eResponse retry = client.post("/rest/integrations/" + intId + "/insights/retry-failed?workflowDefinitionId=" + wfId, Map.of());
            assertEquals(200, retry.status(), retry.body());
            String retriedExecId = retry.str("results[0].newExecutionId");
            assertNotNull(retriedExecId);
            WorkflowExecution retried = execRepo.findById(retriedExecId).orElseThrow();
            assertEquals(1, retried.getWorkflowVersion());

            // Also verify legacy migration idempotency for pre-versioning active webhook workflow
            WorkflowDefinitionRepository defRepo = bean(WorkflowDefinitionRepository.class);
            DataTransformTaskParameters legacyParams = new DataTransformTaskParameters();
            legacyParams.setOperation(TransformOperation.JSON_EXTRACT);
            legacyParams.setInputData(Map.of("marker", "legacy-ok"));
            legacyParams.setExpression("$.marker");

            WorkflowTask legacyTask = new WorkflowTask();
            legacyTask.setTaskId("legacy_t1");
            legacyTask.setType(TaskType.DATA_TRANSFORM);
            legacyTask.setParameters(legacyParams);

            WorkflowDefinition legacy = WorkflowDefinition.builder()
                    .organizationId("demo-org")
                    .name("Legacy-Webhook-WF")
                    .tasks(List.of(legacyTask))
                    .trigger(TriggerConfig.builder()
                            .type(TriggerType.WEBHOOK)
                            .webhook(WebhookConfig.builder()
                                    .active(true)
                                    .inbound(WebhookInboundConfig.builder()
                                            .verificationMode(WebhookVerificationMode.HMAC_SHA256)
                                            .headerName("X-Webhook-Signature")
                                            .secret("legacy-secret")
                                            .build())
                                    .build())
                            .build())
                    .status(null)
                    .publishedVersion(null)
                    .build();
            legacy = defRepo.save(legacy);

            DataMigrationStartupRunner runner = bean(DataMigrationStartupRunner.class);
            runner.runMigrations();
            runner.runMigrations(); // idempotent second pass

            WorkflowDefinition migrated = defRepo.findById(legacy.getId()).orElseThrow();
            assertEquals(WorkflowStatus.PUBLISHED, migrated.getStatus());
            assertNotNull(migrated.getPublishedVersion(),
                    "Active legacy webhook workflow must be migrated with non-null publishedVersion");
            assertEquals(1, migrated.getPublishedVersion());
            assertFalse(migrated.isHasUnpublishedChanges());

            WorkflowVersionRepository verRepo = bean(WorkflowVersionRepository.class);
            assertEquals(1, verRepo.findByOrganizationIdAndWorkflowDefinitionIdOrderByVersionDesc(
                    "demo-org", legacy.getId(), PageRequest.of(0, 10)).getTotalElements());

            // Verify inbound webhook call to the migrated legacy workflow still succeeds and pins v1
            String legacyCallbackPath = extractWebhookCallbackPath(client, legacy.getId());
            String legacyBody = "{\"legacy\":true}";
            E2eResponse legacyInbound = client.raw("POST", legacyCallbackPath, legacyBody,
                    Map.of("X-Webhook-Signature", computeHmacSha256Hex("legacy-secret", legacyBody)),
                    Map.of(), false);
            assertEquals(200, legacyInbound.status(), legacyInbound.body());

            final String legacyWfId = legacy.getId();
            pollUntil(Duration.ofSeconds(5), "migrated legacy webhook execution completes with v1", () -> {
                E2eResponse execs = client.get("/rest/executions?page=0&size=20");
                if (!execs.is2xx()) {
                    return false;
                }
                for (JsonNode ex : execs.path("content")) {
                    if (legacyWfId.equals(ex.path("workflowDefinitionId").asText())
                            && "COMPLETED".equals(ex.path("status").asText())) {
                        assertEquals(1, ex.path("workflowVersion").asInt());
                        assertEquals("legacy-ok", historyDetail(ex).str("taskOutputs.legacy_t1.result"));
                        return true;
                    }
                }
                return false;
            });
        }
    }

    private void assertHistoryProjection(JsonNode row) {
        assertNotNull(row);
        assertFalse(row.has("triggerInputs"), "History must not include raw trigger inputs");
        assertFalse(row.has("taskOutputs"), "History must not include raw task outputs");
        assertFalse(row.has("organizationId"), "History must not include tenant identifiers");
        assertTrue(row.path("id").isTextual() && !row.path("id").asText().isBlank());
        for (JsonNode task : row.path("taskExecutionSummaries")) {
            assertFalse(task.has("taskExecutionId"), "History must not include task execution IDs");
        }
    }

    private E2eResponse historyDetail(JsonNode row) {
        assertHistoryProjection(row);
        E2eResponse detail = client.get("/rest/executions/" + row.path("id").asText());
        assertEquals(200, detail.status(), detail.body());
        assertEquals(row.path("id"), detail.path("id"));
        assertEquals(row.path("workflowVersion"), detail.path("workflowVersion"));
        return detail;
    }

    private String extractWebhookCallbackPath(E2eApiClient targetClient, String wfId) {
        E2eResponse state = targetClient.get("/rest/workflows/" + wfId + "/trigger/webhook/state");
        assertEquals(200, state.status(), state.body());
        String fullUrl = state.str("webhookUrl");
        assertNotNull(fullUrl, "Expected webhookUrl in state: " + state.body());
        int idx = fullUrl.indexOf("/rest/webhook-events/");
        assertTrue(idx >= 0, "Unexpected webhookUrl format: " + fullUrl);
        return fullUrl.substring(idx);
    }
}
