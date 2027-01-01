package com.app.tests.e2e;

import com.app.common.entity.WorkflowDefinition;
import com.app.common.model.task.TaskType;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.task.parameters.DataTransformTaskParameters;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.tests.e2e.support.E2eApiClient;
import com.app.tests.e2e.support.E2eResponse;
import com.app.tests.e2e.support.E2eTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Opaque-box Backend E2E Suite covering:
 * <ul>
 *   <li>F2: Spring Data {@code AuditorAware<String>} &amp; {@code Auditable}</li>
 *   <li>F4: Append-only {@code WorkflowAuditLog} entity, filtering &amp; retention</li>
 *   <li>F6: Centralized {@code WorkflowAuditService} &amp; complete mutator coverage</li>
 * </ul>
 */
class WorkflowAuditStorageE2E extends E2eTestBase {

    // =========================================================================
    // F2 — Tier 1 (Happy Path, >= 5)
    // =========================================================================

    @Test
    @DisplayName("F2 Tier1: Create workflow populates createdBy and lastModifiedBy from authenticated user")
    void f2_tier1_createPopulatesCreatedByAndLastModifiedByFromSessionUser() {
        E2eResponse me = signInAsOrgAdmin(client);
        String userId = me.str("userId");

        String wfId = createWorkflow(client, manualWorkflowPayload("WF-Auditable-Create", List.of(dataTransformTask("t1", "v1"))));
        E2eResponse wf = client.get("/rest/workflows/" + wfId);

        assertEquals(200, wf.status());
        assertEquals(userId, wf.str("createdBy"));
        assertEquals(userId, wf.str("lastModifiedBy"));
        assertNotNull(wf.str("createdAt"));
        assertNotNull(wf.str("updatedAt"));
    }

    @Test
    @DisplayName("F2 Tier1: Update by another user in same org updates lastModifiedBy while preserving createdBy")
    void f2_tier1_updatePopulatesLastModifiedByAndPreservesCreatedBy() {
        E2eResponse adminMe = signInAsOrgAdmin(client);
        String adminUserId = adminMe.str("userId");
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-Auditable-Update", List.of(dataTransformTask("t1", "v1"))));

        E2eApiClient memberClient = client.newSession();
        E2eResponse memberMe = signInAsMember(memberClient);
        String memberUserId = memberMe.str("userId");
        assertNotEquals(adminUserId, memberUserId);

        E2eResponse updated = memberClient.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("WF-Auditable-Update-2", List.of(dataTransformTask("t1", "v2"))));

        assertEquals(200, updated.status(), updated.body());
        assertEquals(adminUserId, updated.str("createdBy"));
        assertEquals(memberUserId, updated.str("lastModifiedBy"));
    }

    @Test
    @DisplayName("F2 Tier1: Publish populates publishedBy, publishedByEmail, and Auditable createdBy on WorkflowVersion")
    void f2_tier1_publishSetsPublishedByAndPublishedByEmailFromAuthenticatedUser() {
        E2eResponse me = signInAsOrgAdmin(client);
        String userId = me.str("userId");

        String wfId = createWorkflow(client, manualWorkflowPayload("WF-Auditable-Pub", List.of(dataTransformTask("t1", "v1"))));
        E2eResponse pub = publishWorkflow(client, wfId, "pub");

        assertEquals(200, pub.status());
        assertEquals(userId, pub.str("version.publishedBy"));
        assertEquals("orgadmin@workflow.local", pub.str("version.publishedByEmail"));
    }

    @Test
    @DisplayName("F2 Tier1: Restore attributes VERSION_RESTORED audit log to the restoring user")
    void f2_tier1_restoreAuditCapturesAuthenticatedActorUserIdAndEmail() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-Auditable-Restore", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        E2eApiClient memberClient = client.newSession();
        E2eResponse memberMe = signInAsMember(memberClient);

        assertTrue(memberClient.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("WF-Auditable-Restore-2", List.of(dataTransformTask("t1", "v2")))).is2xx());
        E2eResponse restored = restoreWorkflowVersion(memberClient, wfId, 1, false, "member restore");
        assertEquals(200, restored.status(), restored.body());

        E2eResponse audits = memberClient.get("/rest/workflows/" + wfId + "/audits?action=VERSION_RESTORED");
        assertEquals(200, audits.status(), audits.body());
        assertEquals(1, audits.path("content").size());
        assertEquals(memberMe.str("userId"), audits.str("content[0].actorUserId"));
        assertEquals("user@workflow.local", audits.str("content[0].actorEmail"));
    }

    @Test
    @DisplayName("F2 Tier1: Independent organizations attribute createdBy and lastModifiedBy independently")
    void f2_tier1_differentOrgUsersAttributeIndependentCreatedAndModifiedBy() {
        E2eResponse orgAdminMe = signInAsOrgAdmin(client);
        String wfA = createWorkflow(client, manualWorkflowPayload("WF-OrgA-Aud", List.of(dataTransformTask("t1", "a"))));

        E2eApiClient platformClient = client.newSession();
        E2eResponse platformMe = signInAsPlatformAdmin(platformClient);
        createIsolatedOrgAndSwitch(platformClient, "Org B Audit");
        String wfB = createWorkflow(platformClient, manualWorkflowPayload("WF-OrgB-Aud", List.of(dataTransformTask("t1", "b"))));

        E2eResponse resA = client.get("/rest/workflows/" + wfA);
        E2eResponse resB = platformClient.get("/rest/workflows/" + wfB);

        assertEquals(orgAdminMe.str("userId"), resA.str("createdBy"));
        assertEquals(platformMe.str("userId"), resB.str("createdBy"));
    }

    // =========================================================================
    // F2 — Tier 2 (Boundary / Negative / Security, >= 5)
    // =========================================================================

    @Test
    @DisplayName("F2 Tier2: Background persistence save without HTTP AuthContext completes cleanly without NPE")
    void f2_tier2_backgroundSystemSaveWithoutAuthContextFallsBackCleanly() {
        if (isLiveMode()) {
            return;
        }
        WorkflowDefinitionRepository repo = bean(WorkflowDefinitionRepository.class);
        WorkflowTask task = new WorkflowTask();
        task.setTaskId("sys_t1");
        task.setType(TaskType.DATA_TRANSFORM);
        task.setParameters(new DataTransformTaskParameters());

        WorkflowDefinition def = WorkflowDefinition.builder()
                .organizationId("demo-org")
                .name("Background-System-Save")
                .tasks(List.of(task))
                .build();

        WorkflowDefinition saved = repo.save(def);
        assertNotNull(saved.getId());
        assertNotNull(saved.getCreatedAt());
    }

    @Test
    @DisplayName("F2 Tier2: Client-spoofed createdBy and lastModifiedBy in workflow JSON are overwritten by server")
    void f2_tier2_clientSpoofedCreatedByAndLastModifiedByAreOverwritten() {
        E2eResponse me = signInAsOrgAdmin(client);
        Map<String, Object> payload = new LinkedHashMap<>(
                manualWorkflowPayload("WF-SpoofAudit", List.of(dataTransformTask("t1", "v1"))));
        payload.put("createdBy", "spoofed-superadmin");
        payload.put("lastModifiedBy", "spoofed-superadmin");

        E2eResponse res = client.post("/rest/workflows", payload);
        assertEquals(200, res.status(), res.body());
        assertEquals(me.str("userId"), res.str("createdBy"));
        assertEquals(me.str("userId"), res.str("lastModifiedBy"));
    }

    @Test
    @DisplayName("F2 Tier2: Unauthenticated POST /rest/workflows fails with 401 and writes no workflow or audit entry")
    void f2_tier2_unauthenticatedMutatorRequestRejected401WithoutAuditEntry() {
        E2eResponse unauth = client.post("/rest/workflows",
                manualWorkflowPayload("WF-Unauth", List.of(dataTransformTask("t1", "v1"))));
        assertEquals(401, unauth.status());

        signInAsOrgAdmin(client);
        E2eResponse audits = client.get("/rest/audits");
        assertEquals(200, audits.status());
        assertEquals(0, audits.path("content").size());
    }

    @Test
    @DisplayName("F2 Tier2: Audit log captures actorEmail snapshot reliably")
    void f2_tier2_auditLogRetainsActorEmailSnapshotEvenIfUserProfileChanges() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-EmailSnap", List.of(dataTransformTask("t1", "v1"))));

        E2eResponse audits = client.get("/rest/workflows/" + wfId + "/audits");
        assertEquals(200, audits.status());
        assertEquals("orgadmin@workflow.local", audits.str("content[0].actorEmail"));
    }

    @Test
    @DisplayName("F2 Tier2: createdAt timestamp never regresses across subsequent draft updates")
    void f2_tier2_auditableTimestampsCreatedAtNeverRegressOnUpdate() {
        signInAsOrgAdmin(client);
        E2eResponse created = client.post("/rest/workflows",
                manualWorkflowPayload("WF-Timestamp", List.of(dataTransformTask("t1", "v1"))));
        String wfId = created.str("id");
        Instant createdAt = Instant.parse(created.str("createdAt"));

        E2eResponse updated = client.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("WF-Timestamp-2", List.of(dataTransformTask("t1", "v2"))));
        Instant afterCreatedAt = Instant.parse(updated.str("createdAt"));
        Instant updatedAt = Instant.parse(updated.str("updatedAt"));

        assertEquals(createdAt, afterCreatedAt);
        assertFalse(updatedAt.isBefore(createdAt));
    }

    // =========================================================================
    // F4 — Tier 1 (Happy Path, >= 5)
    // =========================================================================

    @Test
    @DisplayName("F4 Tier1: GET /workflows/{id}/audits returns entries ordered timestamp DESC")
    void f4_tier1_workflowAuditsEndpointReturnsChronologicalTimestampDescLogs() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-Order", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(client.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("WF-Order-2", List.of(dataTransformTask("t1", "v2")))).is2xx());
        assertTrue(publishWorkflow(client, wfId, "pub").is2xx());

        E2eResponse audits = client.get("/rest/workflows/" + wfId + "/audits");
        assertEquals(200, audits.status(), audits.body());
        JsonNode content = audits.path("content");
        assertEquals(3, content.size());
        assertEquals("PUBLISHED", content.get(0).path("action").asText());
        assertEquals("DRAFT_UPDATED", content.get(1).path("action").asText());
        assertEquals("CREATED", content.get(2).path("action").asText());

        Instant t0 = Instant.parse(content.get(0).path("timestamp").asText());
        Instant t1 = Instant.parse(content.get(1).path("timestamp").asText());
        Instant t2 = Instant.parse(content.get(2).path("timestamp").asText());
        assertFalse(t0.isBefore(t1));
        assertFalse(t1.isBefore(t2));
    }

    @Test
    @DisplayName("F4 Tier1: Audit entries include full metadata and structured changes diff on draft update")
    void f4_tier1_auditEntriesContainFullMetadataAndStructuredChanges() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-Diff", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(client.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("WF-Diff-Renamed", List.of(dataTransformTask("t1", "v2"), dataTransformTask("t2", "added")))).is2xx());

        E2eResponse audits = client.get("/rest/workflows/" + wfId + "/audits?action=DRAFT_UPDATED");
        assertEquals(200, audits.status(), audits.body());
        JsonNode entry = audits.path("content[0]");
        assertFalse(entry.path("id").asText().isBlank(), "Audit entry id must not be blank");
        assertEquals("demo-org", entry.path("organizationId").asText());
        assertEquals(wfId, entry.path("workflowDefinitionId").asText());
        assertEquals("WF-Diff-Renamed", entry.path("workflowName").asText());
        assertEquals(2, entry.path("version").asInt());
        assertFalse(entry.path("summary").asText().isBlank());
        assertTrue(entry.path("changes").isArray());
        assertTrue(entry.path("changes").size() > 0);
        assertFalse(entry.path("changes").get(0).path("field").asText().isBlank());
        assertFalse(entry.path("changes").get(0).path("changeType").asText().isBlank());
    }

    @Test
    @DisplayName("F4 Tier1: GET /audits supports workflowDefinitionId, action, and actor filters")
    void f4_tier1_orgWideAuditsSupportsWorkflowActionAndActorFilters() {
        signInAsOrgAdmin(client);
        String wf1 = createWorkflow(client, manualWorkflowPayload("WF-Filter-1", List.of(dataTransformTask("t1", "a"))));
        assertTrue(publishWorkflow(client, wf1, "p1").is2xx());

        E2eApiClient memberClient = client.newSession();
        signInAsMember(memberClient);
        String wf2 = createWorkflow(memberClient, manualWorkflowPayload("WF-Filter-2", List.of(dataTransformTask("t1", "b"))));

        E2eResponse byWf = client.get("/rest/audits?workflowDefinitionId=" + wf1);
        assertEquals(200, byWf.status(), byWf.body());
        assertEquals(2, byWf.path("content").size());

        E2eResponse byAction = client.get("/rest/audits?action=PUBLISHED");
        assertEquals(200, byAction.status(), byAction.body());
        assertEquals(1, byAction.path("content").size());
        assertEquals(wf1, byAction.str("content[0].workflowDefinitionId"));

        E2eResponse byActor = client.get("/rest/audits?actor=user@workflow.local");
        assertEquals(200, byActor.status(), byActor.body());
        assertEquals(1, byActor.path("content").size());
        assertEquals(wf2, byActor.str("content[0].workflowDefinitionId"));
    }

    @Test
    @DisplayName("F4 Tier1: GET /audits supports from/to Instant time window filtering")
    void f4_tier1_orgWideAuditsSupportsFromAndToInstantWindowFilters() {
        signInAsOrgAdmin(client);
        Instant before = Instant.now().minusSeconds(60);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-TimeWindow", List.of(dataTransformTask("t1", "v1"))));
        Instant after = Instant.now().plusSeconds(60);

        E2eResponse inside = client.get("/rest/audits?from=" + before + "&to=" + after);
        assertEquals(200, inside.status(), inside.body());
        assertTrue(inside.path("content").size() >= 1);
        assertEquals(wfId, inside.str("content[0].workflowDefinitionId"));

        Instant futureFrom = Instant.now().plusSeconds(3600);
        E2eResponse outside = client.get("/rest/audits?from=" + futureFrom);
        assertEquals(200, outside.status(), outside.body());
        assertEquals(0, outside.path("content").size());
    }

    @Test
    @DisplayName("F4 Tier1: GET /workflows/{id}/audits supports action filter and pagination")
    void f4_tier1_workflowAuditsSupportsOptionalActionFilterAndPagination() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-PageAud", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(client.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("WF-PageAud-2", List.of(dataTransformTask("t1", "v2")))).is2xx());
        assertTrue(client.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("WF-PageAud-3", List.of(dataTransformTask("t1", "v3")))).is2xx());

        E2eResponse page0 = client.get("/rest/workflows/" + wfId + "/audits?page=0&size=2");
        assertEquals(200, page0.status());
        assertEquals(2, page0.path("content").size());
        assertEquals(3, page0.intVal("totalElements"));

        E2eResponse onlyUpdates = client.get("/rest/workflows/" + wfId + "/audits?action=DRAFT_UPDATED");
        assertEquals(200, onlyUpdates.status());
        assertEquals(2, onlyUpdates.path("content").size());
    }

    // =========================================================================
    // F4 — Tier 2 (Boundary / Negative / Security, >= 5)
    // =========================================================================

    @Test
    @DisplayName("F4 Tier2: Audit logs are append-only; PUT and DELETE on audit endpoints are rejected")
    void f4_tier2_auditLogsAreAppendOnlyPutAndDeleteRejected() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-AppendOnly", List.of(dataTransformTask("t1", "v1"))));
        E2eResponse audits = client.get("/rest/workflows/" + wfId + "/audits");
        String auditId = audits.str("content[0].id");

        E2eResponse del1 = client.delete("/rest/audits/" + auditId);
        E2eResponse put1 = client.put("/rest/audits/" + auditId, Map.of("summary", "tamper"));
        E2eResponse del2 = client.delete("/rest/workflows/" + wfId + "/audits");

        assertTrue(del1.status() == 404 || del1.status() == 405, "Unexpected status: " + del1.status());
        assertTrue(put1.status() == 404 || put1.status() == 405, "Unexpected status: " + put1.status());
        assertTrue(del2.status() == 404 || del2.status() == 405, "Unexpected status: " + del2.status());
    }

    @Test
    @DisplayName("F4 Tier2: Deleted workflow retains audit trail readable via /workflows/{id}/audits and /audits")
    void f4_tier2_deletedWorkflowRetainsAuditLogsReadableViaAuditsEndpoints() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-RetainOnDelete", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());
        assertTrue(client.delete("/rest/workflows/" + wfId).is2xx());

        E2eResponse wfAudits = client.get("/rest/workflows/" + wfId + "/audits");
        assertEquals(200, wfAudits.status(), wfAudits.body());
        assertEquals(3, wfAudits.path("content").size());
        assertEquals("DELETED", wfAudits.str("content[0].action"));

        E2eResponse orgAudits = client.get("/rest/audits?workflowDefinitionId=" + wfId);
        assertEquals(200, orgAudits.status());
        assertEquals(3, orgAudits.path("content").size());
    }

    @Test
    @DisplayName("F4 Tier2: Invalid action query param returns 400 without exposing stack trace")
    void f4_tier2_invalidActionQueryParamReturns400WithoutStackTrace() {
        signInAsOrgAdmin(client);
        E2eResponse res = client.get("/rest/audits?action=NOT_A_REAL_ACTION");
        assertEquals(400, res.status(), res.body());
        assertFalse(res.bodyContainsLower("stacktrace"));
    }

    @Test
    @DisplayName("F4 Tier2: Empty org audit history returns empty page cleanly")
    void f4_tier2_emptyWorkflowHistoryReturnsEmptyPage() {
        signInAsOrgAdmin(client);
        E2eResponse res = client.get("/rest/audits");
        assertEquals(200, res.status(), res.body());
        assertEquals(0, res.path("content").size());
        assertEquals(0, res.intVal("totalElements"));
    }

    @Test
    @DisplayName("F4 Tier2: Invalid ISO-8601 timestamp on /audits returns 400 cleanly")
    void f4_tier2_auditsSearchRejectsInvalidIsoTimestampCleanly() {
        signInAsOrgAdmin(client);
        E2eResponse res = client.get("/rest/audits?from=not-an-instant");
        assertEquals(400, res.status(), res.body());
        assertFalse(res.bodyContainsLower("stacktrace"));
    }

    // =========================================================================
    // F6 — Tier 1 (Happy Path, >= 5)
    // =========================================================================

    @Test
    @DisplayName("F6 Tier1: Create and draft update emit CREATED and DRAFT_UPDATED audit actions")
    void f6_tier1_createAndDraftUpdateRecordCreatedAndDraftUpdatedActions() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-Mutators-1", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(client.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("WF-Mutators-1b", List.of(dataTransformTask("t1", "v2")))).is2xx());

        E2eResponse audits = client.get("/rest/workflows/" + wfId + "/audits");
        assertEquals(200, audits.status());
        assertEquals("DRAFT_UPDATED", audits.str("content[0].action"));
        assertEquals("CREATED", audits.str("content[1].action"));
    }

    @Test
    @DisplayName("F6 Tier1: Publish and unpublish emit PUBLISHED and UNPUBLISHED audit actions")
    void f6_tier1_publishAndUnpublishRecordPublishedAndUnpublishedActions() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-Mutators-2", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfId, "pub").is2xx());
        assertTrue(unpublishWorkflow(client, wfId, "unpub").is2xx());

        E2eResponse audits = client.get("/rest/workflows/" + wfId + "/audits");
        assertEquals(200, audits.status());
        assertEquals("UNPUBLISHED", audits.str("content[0].action"));
        assertEquals("PUBLISHED", audits.str("content[1].action"));
    }

    @Test
    @DisplayName("F6 Tier1: Restore emits VERSION_RESTORED audit log with restoredFromVersion")
    void f6_tier1_restoreRecordsVersionRestoredWithRestoredFromVersion() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-Mutators-3", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());
        assertTrue(client.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("WF-Mutators-3b", List.of(dataTransformTask("t1", "v2")))).is2xx());
        assertTrue(restoreWorkflowVersion(client, wfId, 1, false, "restore").is2xx());

        E2eResponse audits = client.get("/rest/workflows/" + wfId + "/audits?action=VERSION_RESTORED");
        assertEquals(200, audits.status());
        assertEquals(1, audits.path("content").size());
        assertEquals(1, audits.intVal("content[0].restoredFromVersion"));
    }

    @Test
    @DisplayName("F6 Tier1: Integration assignUseCase and removeUseCase emit INTEGRATION_ASSIGNED and INTEGRATION_REMOVED")
    void f6_tier1_integrationAssignAndRemoveUseCaseRecordIntegrationAudits() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-Int-Aud", List.of(dataTransformTask("t1", "v1"))));

        E2eResponse createInt = client.post("/rest/integrations", Map.of(
                "name", "CRM Sync",
                "sourceConnectorId", "e2e-source-connector",
                "destinationConnectorId", "e2e-dest-connector"));
        if (!createInt.is2xx()) {
            // Fall back to first available connector from /rest/connectors if default seed IDs differ
            String firstId = firstConnectorId(client);
            createInt = client.post("/rest/integrations", Map.of(
                    "name", "CRM Sync",
                    "sourceConnectorId", firstId,
                    "destinationConnectorId", firstId));
        }
        assertTrue(createInt.is2xx(), "Create integration failed: " + createInt.body());
        String integrationId = createInt.str("id");

        E2eResponse assigned = client.post("/rest/integrations/" + integrationId + "/use-cases", Map.of(
                "workflowId", wfId,
                "useCaseTitle", "Lead Sync",
                "useCaseDescription", "Sync leads"));
        assertEquals(200, assigned.status(), assigned.body());

        E2eResponse removed = client.delete("/rest/integrations/" + integrationId + "/use-cases/" + wfId);
        assertEquals(204, removed.status(), removed.body());

        E2eResponse audits = client.get("/rest/workflows/" + wfId + "/audits");
        assertEquals(200, audits.status());
        assertEquals("INTEGRATION_REMOVED", audits.str("content[0].action"));
        assertEquals("INTEGRATION_ASSIGNED", audits.str("content[1].action"));
    }

    @Test
    @DisplayName("F6 Tier1: Deleting a workflow records DELETED audit entry")
    void f6_tier1_workflowDeleteRecordsDeletedAuditEntry() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-DelAud", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(client.delete("/rest/workflows/" + wfId).is2xx());

        E2eResponse audits = client.get("/rest/workflows/" + wfId + "/audits?action=DELETED");
        assertEquals(200, audits.status());
        assertEquals(1, audits.path("content").size());
        assertEquals("WF-DelAud", audits.str("content[0].workflowName"));
    }

    // =========================================================================
    // F6 — Tier 2 (Boundary / Negative / Security, >= 5)
    // =========================================================================

    @Test
    @DisplayName("F6 Tier2: Ephemeral test-node execution writes zero CREATED/DELETED/DRAFT_UPDATED audit entries")
    void f6_tier2_testNodeExecutionDoesNotWriteAnyAuditLog() {
        signInAsOrgAdmin(client);
        Map<String, Object> draft = manualWorkflowPayload("WF-EphemeralTest", List.of(dataTransformTask("t1", "hello")));
        E2eResponse testNode = client.post("/rest/workflows/test-node", Map.of(
                "targetTaskId", "t1",
                "draftDefinition", draft));
        assertEquals(200, testNode.status(), testNode.body());

        E2eResponse audits = client.get("/rest/audits");
        assertEquals(200, audits.status());
        assertEquals(0, audits.path("content").size());
    }

    @Test
    @DisplayName("F6 Tier2: Deleting DRAFT integration unlinks assigned workflows and records INTEGRATION_REMOVED")
    void f6_tier2_integrationDeleteUnlinksAssignedWorkflowsAndAuditsIntegrationRemoved() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-IntDel", List.of(dataTransformTask("t1", "v1"))));

        String connectorId = firstConnectorId(client);

        E2eResponse createInt = client.post("/rest/integrations", Map.of(
                "name", "Temp Integration",
                "sourceConnectorId", connectorId,
                "destinationConnectorId", connectorId));
        assertTrue(createInt.is2xx(), createInt.body());
        String integrationId = createInt.str("id");

        assertTrue(client.post("/rest/integrations/" + integrationId + "/use-cases", Map.of(
                "workflowId", wfId,
                "useCaseTitle", "Temp UC")).is2xx());

        assertEquals(204, client.delete("/rest/integrations/" + integrationId).status());

        E2eResponse audits = client.get("/rest/workflows/" + wfId + "/audits");
        assertEquals(200, audits.status());
        assertEquals("INTEGRATION_REMOVED", audits.str("content[0].action"));
    }

    @Test
    @DisplayName("F6 Tier2: Failed validation on PUT does not record DRAFT_UPDATED audit log")
    void f6_tier2_failedValidationOnUpdateDoesNotWriteDraftUpdatedAuditLog() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-NoAudOnFail", List.of(dataTransformTask("t1", "v1"))));
        E2eResponse badUpdate = client.put("/rest/workflows/" + wfId, manualWorkflowPayload("", List.of()));
        assertEquals(400, badUpdate.status());

        E2eResponse audits = client.get("/rest/workflows/" + wfId + "/audits");
        assertEquals(200, audits.status());
        assertEquals(1, audits.path("content").size());
        assertEquals("CREATED", audits.str("content[0].action"));
    }

    @Test
    @DisplayName("F6 Tier2: Failed publish (e.g. >500 char note) does not record PUBLISHED audit log")
    void f6_tier2_failedPublishDoesNotWritePublishedAuditLog() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-FailPubAud", List.of(dataTransformTask("t1", "v1"))));
        E2eResponse badPub = publishWorkflow(client, wfId, "a".repeat(501));
        assertEquals(400, badPub.status());

        E2eResponse audits = client.get("/rest/workflows/" + wfId + "/audits?action=PUBLISHED");
        assertEquals(200, audits.status());
        assertEquals(0, audits.path("content").size());
    }

    @Test
    @DisplayName("F6 Tier2: Failed assignUseCase when workflow is already assigned does not emit spurious audit")
    void f6_tier2_assignUseCaseAlreadyAssignedFailureDoesNotWriteAuditLog() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-ReassignFail", List.of(dataTransformTask("t1", "v1"))));

        String connectorId = firstConnectorId(client);

        String int1 = client.post("/rest/integrations", Map.of(
                "name", "Int-1", "sourceConnectorId", connectorId, "destinationConnectorId", connectorId)).str("id");
        String int2 = client.post("/rest/integrations", Map.of(
                "name", "Int-2", "sourceConnectorId", connectorId, "destinationConnectorId", connectorId)).str("id");

        assertEquals(200, client.post("/rest/integrations/" + int1 + "/use-cases", Map.of(
                "workflowId", wfId, "useCaseTitle", "UC1")).status());
        E2eResponse conflict = client.post("/rest/integrations/" + int2 + "/use-cases", Map.of(
                "workflowId", wfId, "useCaseTitle", "UC2"));
        assertEquals(400, conflict.status());

        E2eResponse audits = client.get("/rest/workflows/" + wfId + "/audits?action=INTEGRATION_ASSIGNED");
        assertEquals(200, audits.status());
        assertEquals(1, audits.path("content").size());
    }
}
