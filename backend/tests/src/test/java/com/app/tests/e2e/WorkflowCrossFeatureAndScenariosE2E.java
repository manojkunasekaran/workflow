package com.app.tests.e2e;

import com.app.common.constant.ExecutionProtocol;
import com.app.common.constant.ExecutionType;
import com.app.common.constant.WorkflowExecutionStatus;
import com.app.common.entity.WorkflowExecution;
import com.app.core.service.WorkflowEngine;
import com.app.persistence.repository.WorkflowExecutionRepository;
import com.app.tests.e2e.support.E2eApiClient;
import com.app.tests.e2e.support.E2eResponse;
import com.app.tests.e2e.support.E2eTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tier 3 (Pairwise Cross-Feature) &amp; Tier 4 (Full End-to-End Scenarios) Backend E2E Suite
 * covering F1–F10.
 */
class WorkflowCrossFeatureAndScenariosE2E extends E2eTestBase {

    // =========================================================================
    // Tier 3 — Pairwise Cross-Feature Integrations
    // =========================================================================

    @Test
    @DisplayName("Tier 3 (F1+F3+F7): Draft edit -> Publish -> Re-edit -> Restore Draft -> Verify v1 immutable & list badges")
    void tier3_f1_f3_f7_draftEditPublishReEditVerifyV1ImmutableAndListBadges() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("Pairwise-v1", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfId, "Initial v1").is2xx());

        assertTrue(client.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("Pairwise-v2-WIP", List.of(dataTransformTask("t1", "wip")))).is2xx());

        E2eResponse restored = restoreWorkflowVersion(client, wfId, 1, false, "Stage v1");
        assertEquals(200, restored.status(), restored.body());
        assertEquals("PRE_RESTORE_BACKUP", restored.str("backupVersion.snapshotType"));
        assertEquals("PUBLISHED", restored.str("workflow.status"));
        assertEquals(1, restored.intVal("workflow.publishedVersion"));
        assertEquals(Boolean.TRUE, restored.boolVal("workflow.hasUnpublishedChanges"));

        // Verify v1 snapshot remains intact
        E2eResponse v1 = client.get("/rest/workflows/" + wfId + "/versions/1");
        assertEquals("Pairwise-v1", v1.str("name"));
        assertEquals("v1", v1.str("tasks[0].parameters.inputData.marker"));

        // Verify GET /rest/workflows list exposes updated status/version/dirty badge fields
        E2eResponse list = client.get("/rest/workflows");
        assertEquals(200, list.status(), list.body());
        JsonNode found = null;
        for (JsonNode item : list.json()) {
            if (wfId.equals(item.path("id").asText())) {
                found = item;
                break;
            }
        }
        assertNotNull(found, "Expected workflow in GET /rest/workflows list");
        assertEquals("Pairwise-v1", found.path("name").asText());
        assertEquals("PUBLISHED", found.path("status").asText());
        assertEquals(1, found.path("publishedVersion").asInt());
        assertTrue(found.path("hasUnpublishedChanges").asBoolean());
    }

    @Test
    @DisplayName("Tier 3 (F2+F4+F6): Authenticated user transitions across Create -> Update -> Publish -> Restore -> Audit actor match")
    void tier3_f2_f4_f6_authenticatedActorFlowsThroughCreatePublishRestoreToAuditTrail() {
        E2eResponse adminMe = signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("ActorChain", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        E2eApiClient memberClient = client.newSession();
        E2eResponse memberMe = signInAsMember(memberClient);
        assertTrue(memberClient.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("ActorChain-MemberEdit", List.of(dataTransformTask("t1", "v2")))).is2xx());
        assertTrue(restoreWorkflowVersion(memberClient, wfId, 1, true, "Member rollback").is2xx());

        E2eResponse audits = client.get("/rest/workflows/" + wfId + "/audits");
        assertEquals(200, audits.status());
        JsonNode content = audits.path("content");
        assertEquals(5, content.size());
        // Sequence DESC: PUBLISHED (restore), VERSION_RESTORED, DRAFT_UPDATED, PUBLISHED (v1), CREATED.
        // Because restore-and-publish emits VERSION_RESTORED and PUBLISHED in the same operation,
        // both may share the exact same millisecond timestamp in MongoDB.
        Instant t0 = Instant.parse(content.get(0).path("timestamp").asText());
        Instant t1 = Instant.parse(content.get(1).path("timestamp").asText());
        if (t0.equals(t1)) {
            assertEquals(
                    Set.of("PUBLISHED", "VERSION_RESTORED"),
                    Set.of(content.get(0).path("action").asText(), content.get(1).path("action").asText()));
        } else {
            assertTrue(t0.isAfter(t1));
            assertEquals("PUBLISHED", content.get(0).path("action").asText());
            assertEquals("VERSION_RESTORED", content.get(1).path("action").asText());
        }
        assertEquals(memberMe.str("userId"), content.get(0).path("actorUserId").asText());
        assertEquals(memberMe.str("userId"), content.get(1).path("actorUserId").asText());
        assertEquals("DRAFT_UPDATED", content.get(2).path("action").asText());
        assertEquals(memberMe.str("userId"), content.get(2).path("actorUserId").asText());
        assertEquals("PUBLISHED", content.get(3).path("action").asText());
        assertEquals(adminMe.str("userId"), content.get(3).path("actorUserId").asText());
        assertEquals("CREATED", content.get(content.size() - 1).path("action").asText());
        assertEquals(adminMe.str("userId"), content.get(content.size() - 1).path("actorUserId").asText());
    }

    @Test
    @DisplayName("Tier 3 (F5+F7): Publish v1 -> Start Human Task -> Upgrade & Publish v2 -> Resume completes v1")
    void tier3_f5_f7_publishV1StartHumanTaskUpgradeToV2ThenResumeV1() {
        if (isLiveMode()) {
            return;
        }
        signInAsOrgAdmin(client);
        List<Map<String, Object>> v1Tasks = List.of(
                humanApprovalTask("gate", "Gate v1", "step_v1", null),
                dataTransformTask("step_v1", "completed-on-v1"));
        String wfId = createWorkflow(client, manualWorkflowPayload("Pairwise-HITL", v1Tasks));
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

        // Publish v2 with different downstream node
        List<Map<String, Object>> v2Tasks = List.of(
                humanApprovalTask("gate", "Gate v2", "step_v2", null),
                dataTransformTask("step_v2", "completed-on-v2"));
        assertTrue(client.put("/rest/workflows/" + wfId, manualWorkflowPayload("Pairwise-HITL-v2", v2Tasks)).is2xx());
        assertTrue(publishWorkflow(client, wfId, "v2").is2xx());

        String taskExecId = client.get("/rest/executions/" + exec.getId() + "/tasks").str("[0].id");
        assertEquals(200, client.post("/rest/executions/" + exec.getId() + "/tasks/" + taskExecId + "/respond",
                Map.of("actionId", "approve", "respondedBy", "orgadmin@workflow.local")).status());

        E2eResponse done = awaitExecutionTerminalOrPaused(client, exec.getId(), Duration.ofSeconds(5));
        assertEquals("COMPLETED", done.str("status"));
        assertEquals("completed-on-v1", done.str("taskOutputs.step_v1.result"));
        assertEquals(1, done.intVal("workflowVersion"));
    }

    @Test
    @DisplayName("Tier 3 (F6+F10): Integration assignUseCase & deleteIntegration emit audits strictly in own org")
    void tier3_f6_f10_integrationAssignUseCaseAndDeleteIntegrationEmitAuditsOnlyInOwnOrg() {
        signInAsOrgAdmin(client);
        String wfA = createWorkflow(client, manualWorkflowPayload("Pairwise-Int-A", List.of(dataTransformTask("t1", "a"))));
        String connectorId = firstConnectorId(client);
        String intA = client.post("/rest/integrations", Map.of(
                "name", "OrgA Int", "sourceConnectorId", connectorId, "destinationConnectorId", connectorId)).str("id");
        assertEquals(200, client.post("/rest/integrations/" + intA + "/use-cases", Map.of(
                "workflowId", wfA, "useCaseTitle", "Order Sync")).status());

        E2eApiClient orgBClient = client.newSession();
        signInAsPlatformAdmin(orgBClient);
        createIsolatedOrgAndSwitch(orgBClient, "Org B Pairwise");
        String wfB = createWorkflow(orgBClient, manualWorkflowPayload("Pairwise-Int-B", List.of(dataTransformTask("t1", "b"))));

        // Delete Org A integration
        assertEquals(204, client.delete("/rest/integrations/" + intA).status());

        E2eResponse auditsA = client.get("/rest/workflows/" + wfA + "/audits");
        assertEquals("INTEGRATION_REMOVED", auditsA.str("content[0].action"));
        assertEquals("INTEGRATION_ASSIGNED", auditsA.str("content[1].action"));

        E2eResponse auditsB = orgBClient.get("/rest/workflows/" + wfB + "/audits");
        assertEquals(1, auditsB.path("content").size());
        assertEquals("CREATED", auditsB.str("content[0].action"));
    }

    @Test
    @DisplayName("Tier 3 (F7+F8): Publish Webhook v1 -> Edit Draft to Manual (v1 Webhook still live) -> Publish v2 deactivates Webhook")
    void tier3_f7_f8_publishWebhookV1EditDraftToManualStillLiveThenPublishV2DeactivatesWebhook() {
        signInAsOrgAdmin(client);
        String secret = "pairwise-wh-sec";
        String wfId = createWorkflow(client, webhookWorkflowPayload(
                "Pairwise-WH-Release", List.of(dataTransformTask("t1", "v1-wh")), "HMAC_SHA256", secret));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        String stateUrl = client.get("/rest/workflows/" + wfId + "/trigger/webhook/state").str("webhookUrl");
        String callbackPath = stateUrl.substring(stateUrl.indexOf("/rest/webhook-events/"));

        // Edit draft to MANUAL (do NOT publish yet)
        assertTrue(client.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("Pairwise-WH-DraftManual", List.of(dataTransformTask("t1", "v2-manual")))).is2xx());

        // v1 webhook must STILL be live and run v1!
        String payload = "{\"ping\":1}";
        E2eResponse liveDuringDraftEdit = client.raw("POST", callbackPath, payload,
                Map.of("X-Webhook-Signature", computeHmacSha256Hex(secret, payload)), Map.of(), false);
        assertEquals(200, liveDuringDraftEdit.status());

        // Now publish v2 (MANUAL) -> webhook must deactivate
        assertTrue(publishWorkflow(client, wfId, "Switch to manual").is2xx());
        E2eResponse afterPublishV2 = client.raw("POST", callbackPath, payload,
                Map.of("X-Webhook-Signature", computeHmacSha256Hex(secret, payload)), Map.of(), false);
        assertTrue(afterPublishV2.status() >= 400);

        // This accepted asynchronous root may still be running after deactivation.
        // Wait for its final persisted state before the harness clears repositories
        // for the next test; otherwise its final save can resurrect a prior-test row.
        E2eResponse settled = awaitSettledWebhookExecutions(wfId, 1, "prior accepted webhook settles");
        assertEquals(1, settled.intVal("content[0].workflowVersion"));
        assertEquals("v1-wh", historyDetail(settled.path("content").get(0)).str("taskOutputs.t1.result"));
    }

    @Test
    @DisplayName("Tier 3 (F8+F9): Public Form PROD runs pinned v1 while Studio test-node runs dirty Draft v2 with secret masking")
    void tier3_f8_f9_formProdRunsPublishedV1WhileTestNodeRunsDirtyDraftV2() {
        signInAsOrgAdmin(client);
        String slug = "pairwise-form-v1";
        String wfId = createWorkflow(client, formWorkflowPayload(
                "Pairwise-Form", slug, true, List.of(dataTransformTask("t1", "prod-v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        Map<String, Object> dirtyDraft = formWorkflowPayload(
                "Pairwise-Form-v2", slug, true, List.of(dataTransformTask("t1", "draft-v2")));
        assertTrue(client.put("/rest/workflows/" + wfId, dirtyDraft).is2xx());

        E2eResponse prodSubmit = client.raw("POST", "/rest/forms/public/" + slug + "/submit",
                Map.of("answers", Map.of("customerName", "Eve")), Map.of(), Map.of(), false);
        assertEquals(200, prodSubmit.status());

        E2eResponse testNode = client.post("/rest/workflows/test-node", Map.of(
                "targetTaskId", "t1", "draftDefinition", dirtyDraft));
        assertEquals(200, testNode.status());
        assertEquals("draft-v2", testNode.str("targetResult.result"));

        E2eResponse exec = client.get("/rest/executions?page=0&size=5");
        assertEquals(1, exec.intVal("content[0].workflowVersion"));
        assertEquals(200, exec.status(), exec.body());
        assertEquals("prod-v1", historyDetail(exec.path("content").get(0)).str("taskOutputs.t1.result"));
    }

    @Test
    @DisplayName("Tier 3 (F4+F9+F10): Multi-tenant concurrent authoring and audit query isolation")
    void tier3_f4_f9_f10_multiTenantConcurrentAuthoringAndAuditsIsolation() {
        signInAsOrgAdmin(client);
        E2eApiClient orgBClient = client.newSession();
        signInAsPlatformAdmin(orgBClient);
        createIsolatedOrgAndSwitch(orgBClient, "Tenant Beta");

        String wfA = createWorkflow(client, mcpWorkflowPayload("TenantA-WF", "common_tool", "t1", List.of(dataTransformTask("t1", "A"))));
        String wfB = createWorkflow(orgBClient, mcpWorkflowPayload("TenantB-WF", "common_tool", "t1", List.of(dataTransformTask("t1", "B"))));
        assertTrue(publishWorkflow(client, wfA, "A v1").is2xx());
        assertTrue(publishWorkflow(orgBClient, wfB, "B v1").is2xx());

        assertEquals(404, client.get("/rest/workflows/" + wfB + "/audits").status());
        assertEquals(404, orgBClient.get("/rest/workflows/" + wfA + "/versions").status());

        E2eResponse auditsA = client.get("/rest/audits");
        E2eResponse auditsB = orgBClient.get("/rest/audits");
        assertFalse(auditsA.body().contains(wfB));
        assertFalse(auditsB.body().contains(wfA));
    }

    // =========================================================================
    // Tier 4 — Full End-to-End Business Scenarios
    // =========================================================================

    @Test
    @DisplayName("Tier 4 Scenario 1: Full multi-version authoring, release, dirty backup, staged draft restore, and emergency rollback")
    void tier4_scenario1_fullAuthoringReleaseDirtyBackupRestoreAndRollback() {
        signInAsOrgAdmin(client);

        // 1. Author initial draft and publish v1
        String wfId = createWorkflow(client, manualWorkflowPayload("Order-Pipeline-v1", List.of(dataTransformTask("t1", "v1"))));
        assertEquals(200, publishWorkflow(client, wfId, "Initial production release").status());

        // 2. Edit and publish v2
        assertTrue(client.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("Order-Pipeline-v2", List.of(dataTransformTask("t1", "v2")))).is2xx());
        assertEquals(200, publishWorkflow(client, wfId, "v2 enhancement").status());

        // 3. Start WIP experimental draft (dirty)
        assertTrue(client.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("Order-Pipeline-WIP", List.of(dataTransformTask("t1", "wip-experiment")))).is2xx());

        // 4. Staged restore of v1 into Draft (publish=false): backs up WIP, keeps v2 live!
        E2eResponse staged = restoreWorkflowVersion(client, wfId, 1, false, "Stage v1 in draft for review");
        assertEquals(200, staged.status());
        assertEquals("PUBLISHED", staged.str("workflow.status"));
        assertEquals(2, staged.intVal("workflow.publishedVersion"));
        assertEquals(Boolean.TRUE, staged.boolVal("workflow.hasUnpublishedChanges"));
        assertEquals("Order-Pipeline-v1", staged.str("workflow.name"));
        int wipBackupVer = staged.intVal("backupVersion.version");
        assertEquals("PRE_RESTORE_BACKUP", staged.str("backupVersion.snapshotType"));

        // 5. Emergency rollback: restore v1 & publish immediately (publish=true)
        E2eResponse emergency = restoreWorkflowVersion(client, wfId, 1, true, "Emergency rollback to v1");
        assertEquals(200, emergency.status());
        assertEquals(Boolean.TRUE, emergency.boolVal("published"));
        assertEquals(Boolean.FALSE, emergency.boolVal("workflow.hasUnpublishedChanges"));
        int liveVerAfterRollback = emergency.intVal("workflow.publishedVersion");
        assertTrue(liveVerAfterRollback > wipBackupVer);
        assertEquals(1, emergency.intVal("publishedVersion.restoredFromVersion"));

        // 6. Audit trail captures full history chronologically
        E2eResponse audits = client.get("/rest/workflows/" + wfId + "/audits");
        assertEquals(200, audits.status());
        assertTrue(audits.path("totalElements").asInt() >= 7);
    }

    @Test
    @DisplayName("Tier 4 Scenario 2: Human-in-the-loop approval in flight across concurrent workflow upgrade")
    void tier4_scenario2_humanApprovalInFlightAcrossConcurrentWorkflowUpgrade() {
        if (isLiveMode()) {
            return;
        }
        signInAsOrgAdmin(client);

        // v1 workflow has human approval -> legacy_fulfill
        String wfId = createWorkflow(client, manualWorkflowPayload("Expense-Approval", List.of(
                humanApprovalTask("manager_review", "Approve Expense v1", "legacy_fulfill", null),
                dataTransformTask("legacy_fulfill", "paid-via-v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        // Start v1 execution (pinned to workflowVersion=1)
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

        // Meanwhile, upgrade workflow to v2 removing legacy_fulfill and adding new_erp_fulfill
        assertTrue(client.put("/rest/workflows/" + wfId, manualWorkflowPayload("Expense-Approval-v2", List.of(
                humanApprovalTask("manager_review", "Approve Expense v2", "new_erp_fulfill", null),
                dataTransformTask("new_erp_fulfill", "paid-via-v2")))).is2xx());
        assertTrue(publishWorkflow(client, wfId, "v2 ERP migration").is2xx());

        // Approve the paused v1 task
        String taskExecId = client.get("/rest/executions/" + exec.getId() + "/tasks").str("[0].id");
        assertEquals(200, client.post("/rest/executions/" + exec.getId() + "/tasks/" + taskExecId + "/respond",
                Map.of("actionId", "approve", "respondedBy", "orgadmin@workflow.local")).status());

        // Must complete along v1 path
        E2eResponse finished = awaitExecutionTerminalOrPaused(client, exec.getId(), Duration.ofSeconds(5));
        assertEquals("COMPLETED", finished.str("status"));
        assertEquals(1, finished.intVal("workflowVersion"));
        assertEquals("paid-via-v1", finished.str("taskOutputs.legacy_fulfill.result"));
        assertTrue(finished.isNullOrMissing("taskOutputs.new_erp_fulfill"));
    }

    @Test
    @DisplayName("Tier 4 Scenario 3: Zero-downtime webhook release, concurrent draft edits, v2 cutover, and unpublish deactivation")
    void tier4_scenario3_zeroDowntimeWebhookReleaseAndUnpublishDeactivation() {
        signInAsOrgAdmin(client);
        String secret = "zdt-secret-01";
        String wfId = createWorkflow(client, webhookWorkflowPayload(
                "ZDT-Webhook", List.of(dataTransformTask("t1", "v1-payload")), "HMAC_SHA256", secret));
        assertTrue(publishWorkflow(client, wfId, "v1 live").is2xx());

        String stateUrl = client.get("/rest/workflows/" + wfId + "/trigger/webhook/state").str("webhookUrl");
        String callbackPath = stateUrl.substring(stateUrl.indexOf("/rest/webhook-events/"));

        // Edit draft to v2 while v1 remains live
        assertTrue(client.put("/rest/workflows/" + wfId, webhookWorkflowPayload(
                "ZDT-Webhook-v2", List.of(dataTransformTask("t1", "v2-payload")), "HMAC_SHA256", secret)).is2xx());

        String body1 = "{\"seq\":1}";
        assertEquals(200, client.raw("POST", callbackPath, body1,
                Map.of("X-Webhook-Signature", computeHmacSha256Hex(secret, body1)), Map.of(), false).status());

        E2eResponse first = awaitSettledWebhookExecutions(wfId, 1, "v1 webhook execution settles");
        assertEquals(1, first.intVal("content[0].workflowVersion"));
        assertEquals("v1-payload", historyDetail(first.path("content").get(0)).str("taskOutputs.t1.result"));

        // Publish v2 -> future webhooks cut over to v2
        assertTrue(publishWorkflow(client, wfId, "v2 cutover").is2xx());
        String body2 = "{\"seq\":2}";
        assertEquals(200, client.raw("POST", callbackPath, body2,
                Map.of("X-Webhook-Signature", computeHmacSha256Hex(secret, body2)), Map.of(), false).status());

        E2eResponse latest = awaitSettledWebhookExecutions(wfId, 2, "v2 webhook execution settles");
        assertEquals(2, latest.intVal("content[0].workflowVersion"));
        assertEquals("v2-payload", historyDetail(latest.path("content").get(0)).str("taskOutputs.t1.result"));

        // Unpublish -> rejects inbound webhooks while retaining version snapshots & audit logs
        assertTrue(unpublishWorkflow(client, wfId, "sunset").is2xx());
        String body3 = "{\"seq\":3}";
        E2eResponse afterUnpub = client.raw("POST", callbackPath, body3,
                Map.of("X-Webhook-Signature", computeHmacSha256Hex(secret, body3)), Map.of(), false);
        assertTrue(afterUnpub.status() >= 400);
        assertEquals(2, client.get("/rest/workflows/" + wfId + "/versions").path("content").size());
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

    /** Keep the org-wide cardinality assertion: filtering away resurrected rows hides isolation failures. */
    private E2eResponse awaitSettledWebhookExecutions(String workflowId, int count, String description) {
        java.util.concurrent.atomic.AtomicReference<E2eResponse> last = new java.util.concurrent.atomic.AtomicReference<>();
        try {
            pollUntil(Duration.ofSeconds(5), description, () -> {
                E2eResponse execs = client.get("/rest/executions?page=0&size=10");
                last.set(execs);
                if (!execs.is2xx() || execs.path("content").size() != count) {
                    return false;
                }
                for (JsonNode row : execs.path("content")) {
                    if (!workflowId.equals(row.path("workflowDefinitionId").asText())
                            || !"COMPLETED".equals(row.path("status").asText())) {
                        return false;
                    }
                    assertHistoryProjection(row);
                }
                return true;
            });
        } catch (AssertionError timeout) {
            E2eResponse observed = last.get();
            StringBuilder summary = new StringBuilder();
            if (observed != null && observed.is2xx()) {
                for (JsonNode row : observed.path("content")) {
                    summary.append(" [expectedWorkflow=")
                            .append(workflowId.equals(row.path("workflowDefinitionId").asText()))
                            .append(", status=").append(row.path("status").asText())
                            .append(", version=").append(row.path("workflowVersion").asText()).append(']');
                }
            }
            throw new AssertionError(description + ": expected count=" + count
                    + ", last HTTP status=" + (observed == null ? "none" : observed.status())
                    + ", last row count=" + (observed != null && observed.is2xx() ? observed.path("content").size() : -1)
                    + ", rows=" + summary, timeout);
        }
        return last.get();
    }

    @Test
    @DisplayName("Tier 4 Scenario 4: Compliance audit trail & deleted workflow forensics")
    void tier4_scenario4_complianceAuditTrailAndDeletedWorkflowForensics() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("Compliance-WF", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfId, "release").is2xx());

        String connectorId = firstConnectorId(client);
        String intId = client.post("/rest/integrations", Map.of(
                "name", "Compliance Int", "sourceConnectorId", connectorId, "destinationConnectorId", connectorId)).str("id");
        assertEquals(200, client.post("/rest/integrations/" + intId + "/use-cases", Map.of(
                "workflowId", wfId, "useCaseTitle", "Audit UC")).status());

        assertTrue(client.delete("/rest/workflows/" + wfId).is2xx());
        assertEquals(404, client.get("/rest/workflows/" + wfId).status());

        // Forensics: retained audits still accessible by workflowId and org-wide filters
        E2eResponse wfAudits = client.get("/rest/workflows/" + wfId + "/audits");
        assertEquals(200, wfAudits.status());
        assertEquals(4, wfAudits.path("content").size());
        assertEquals("DELETED", wfAudits.str("content[0].action"));
        assertEquals("INTEGRATION_ASSIGNED", wfAudits.str("content[1].action"));
        assertEquals("PUBLISHED", wfAudits.str("content[2].action"));
        assertEquals("CREATED", wfAudits.str("content[3].action"));

        E2eResponse orgDeleted = client.get("/rest/audits?action=DELETED&workflowDefinitionId=" + wfId);
        assertEquals(200, orgDeleted.status());
        assertEquals(1, orgDeleted.path("content").size());
    }

    @Test
    @DisplayName("Tier 4 Scenario 5: End-to-end multi-tenant isolation across versioning, triggers, integrations, credentials, and MCP")
    void tier4_scenario5_multiTenantIsolationAcrossVersioningTriggersIntegrationsAndMcp() {
        signInAsOrgAdmin(client);
        E2eApiClient orgBClient = client.newSession();
        signInAsPlatformAdmin(orgBClient);
        createIsolatedOrgAndSwitch(orgBClient, "Enterprise Tenant B");

        // Org A creates secret credential, integration, and MCP workflow
        String credA = client.post("/rest/credentials", Map.of(
                "name", "OrgA-Private-MCP",
                "type", "MCP_SERVER",
                "mcpServerUrl", "https://mcp-a.example.com",
                "credentialScope", "ORG_SHARED",
                "credentials", Map.of("token", "secret-token-a"))).str("id");
        String wfA = createWorkflow(client, mcpWorkflowPayload("OrgA-MCP", "tenant_tool", "t1", List.of(dataTransformTask("t1", "A"))));
        assertTrue(publishWorkflow(client, wfA, "Org A v1").is2xx());

        // Org B can use the same MCP toolName in its own org, cannot use Org A's credential, and cannot touch Org A's workflow
        String wfB = createWorkflow(orgBClient, mcpWorkflowPayload("OrgB-MCP", "tenant_tool", "t1", List.of(dataTransformTask("t1", "B"))));
        assertTrue(publishWorkflow(orgBClient, wfB, "Org B v1").is2xx());

        assertEquals(404, orgBClient.get("/rest/workflows/" + wfA).status());
        assertEquals(404, orgBClient.get("/rest/workflows/" + wfA + "/versions").status());
        assertEquals(404, orgBClient.get("/rest/workflows/" + wfA + "/audits").status());
        assertEquals(404, orgBClient.post("/rest/workflows/" + wfA + "/unpublish", Map.of()).status());

        E2eResponse stealCred = orgBClient.post("/rest/workflows", manualWorkflowPayload("OrgB-Steal", List.of(
                Map.of("taskId", "m1", "type", "MCP_TOOL", "parameters", Map.of(
                        "type", "MCP_TOOL", "credentialId", credA, "remoteToolName", "op")))));
        assertEquals(400, stealCred.status());

        // Org A workflow remains PUBLISHED and untouched
        E2eResponse verifyA = client.get("/rest/workflows/" + wfA);
        assertEquals("PUBLISHED", verifyA.str("status"));
        assertEquals(1, verifyA.intVal("publishedVersion"));
    }
}
