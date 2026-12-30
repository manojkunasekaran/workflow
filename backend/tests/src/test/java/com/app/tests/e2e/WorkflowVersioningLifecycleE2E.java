package com.app.tests.e2e;

import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.persistence.repository.WorkflowVersionRepository;
import com.app.tests.e2e.support.E2eResponse;
import com.app.tests.e2e.support.E2eTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Opaque-box Backend E2E Suite covering:
 * <ul>
 *   <li>F1: {@code WorkflowDefinition} draft/published fields ({@code draftVersion}, {@code publishedVersion}, {@code status}, {@code hasUnpublishedChanges})</li>
 *   <li>F3: Immutable {@code WorkflowVersion} snapshots &amp; unique compound index</li>
 *   <li>F7: Draft Save / Publish / Unpublish / Version Restore lifecycle</li>
 * </ul>
 */
class WorkflowVersioningLifecycleE2E extends E2eTestBase {

    // =========================================================================
    // F1 — Tier 1 (Happy Path, >= 5)
    // =========================================================================

    @Test
    @DisplayName("F1 Tier1: Create workflow initializes draftVersion=1, publishedVersion=null, status=DRAFT, hasUnpublishedChanges=true")
    void f1_tier1_createInitializesDraftVersionOneAndDraftStatus() {
        signInAsOrgAdmin(client);
        E2eResponse res = client.post("/rest/workflows",
                manualWorkflowPayload("WF-Init", List.of(dataTransformTask("t1", "v1"))));

        assertEquals(200, res.status(), res.body());
        assertNotNull(res.str("id"));
        assertEquals(1, res.intVal("draftVersion"));
        assertTrue(res.isNullOrMissing("publishedVersion"));
        assertEquals("DRAFT", res.str("status"));
        assertEquals(Boolean.TRUE, res.boolVal("hasUnpublishedChanges"));
    }

    @Test
    @DisplayName("F1 Tier1: Updating draft increments draftVersion and keeps status=DRAFT with hasUnpublishedChanges=true")
    void f1_tier1_updateIncrementsDraftVersionAndSetsUnpublishedChanges() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-DraftEdit", List.of(dataTransformTask("t1", "v1"))));

        E2eResponse updated = client.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("WF-DraftEdit-2", List.of(dataTransformTask("t1", "v2"))));

        assertEquals(200, updated.status(), updated.body());
        assertEquals(2, updated.intVal("draftVersion"));
        assertEquals("DRAFT", updated.str("status"));
        assertTrue(updated.isNullOrMissing("publishedVersion"));
        assertEquals(Boolean.TRUE, updated.boolVal("hasUnpublishedChanges"));
    }

    @Test
    @DisplayName("F1 Tier1: Publishing sets status=PUBLISHED, publishedVersion=1, and hasUnpublishedChanges=false")
    void f1_tier1_publishSetsPublishedStatusPublishedVersionAndClearsDirtyFlag() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-Publish", List.of(dataTransformTask("t1", "v1"))));

        E2eResponse pub = publishWorkflow(client, wfId, "Initial release");

        assertEquals(200, pub.status(), pub.body());
        assertEquals("PUBLISHED", pub.str("workflow.status"));
        assertEquals(1, pub.intVal("workflow.publishedVersion"));
        assertEquals(Boolean.FALSE, pub.boolVal("workflow.hasUnpublishedChanges"));
        assertEquals(1, pub.intVal("version.version"));
        assertEquals("PUBLISHED", pub.str("version.snapshotType"));
    }

    @Test
    @DisplayName("F1 Tier1: Editing after publish keeps publishedVersion live while marking hasUnpublishedChanges=true")
    void f1_tier1_editAfterPublishKeepsPublishedVersionLiveWhileMarkingHasUnpublishedChanges() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-DirtyAfterPub", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        E2eResponse edited = client.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("WF-DirtyAfterPub-Draft", List.of(dataTransformTask("t1", "v2-draft"))));

        assertEquals(200, edited.status(), edited.body());
        assertEquals("PUBLISHED", edited.str("status"));
        assertEquals(1, edited.intVal("publishedVersion"));
        assertEquals(2, edited.intVal("draftVersion"));
        assertEquals(Boolean.TRUE, edited.boolVal("hasUnpublishedChanges"));
    }

    @Test
    @DisplayName("F1 Tier1: GET /workflows list exposes lifecycle fields for both draft and published workflows")
    void f1_tier1_listWorkflowsExposesDraftPublishedStatusAndDirtyFields() {
        signInAsOrgAdmin(client);
        String draftId = createWorkflow(client, manualWorkflowPayload("WF-List-Draft", List.of(dataTransformTask("t1", "d"))));
        String pubId = createWorkflow(client, manualWorkflowPayload("WF-List-Pub", List.of(dataTransformTask("t1", "p"))));
        assertTrue(publishWorkflow(client, pubId, "go live").is2xx());

        E2eResponse list = client.get("/rest/workflows");
        assertEquals(200, list.status(), list.body());
        JsonNode arr = list.json();
        assertTrue(arr.isArray());

        JsonNode foundDraft = null;
        JsonNode foundPub = null;
        for (JsonNode item : arr) {
            if (draftId.equals(item.path("id").asText())) {
                foundDraft = item;
            }
            if (pubId.equals(item.path("id").asText())) {
                foundPub = item;
            }
        }
        assertNotNull(foundDraft);
        assertEquals("DRAFT", foundDraft.path("status").asText());
        assertTrue(foundDraft.path("hasUnpublishedChanges").asBoolean());
        assertTrue(foundDraft.path("publishedVersion").isNull());

        assertNotNull(foundPub);
        assertEquals("PUBLISHED", foundPub.path("status").asText());
        assertEquals(1, foundPub.path("publishedVersion").asInt());
        assertFalse(foundPub.path("hasUnpublishedChanges").asBoolean());
    }

    // =========================================================================
    // F1 — Tier 2 (Boundary / Negative / Security, >= 5)
    // =========================================================================

    @Test
    @DisplayName("F1 Tier2: Create ignores client-supplied id, organizationId, status, draftVersion, publishedVersion, hasUnpublishedChanges")
    void f1_tier2_createIgnoresClientTamperingOfIdOrgIdAndLifecycleFields() {
        signInAsOrgAdmin(client);
        Map<String, Object> payload = new LinkedHashMap<>(
                manualWorkflowPayload("WF-Tamper", List.of(dataTransformTask("t1", "v1"))));
        payload.put("id", "evil-forced-id");
        payload.put("organizationId", "other-org");
        payload.put("status", "PUBLISHED");
        payload.put("draftVersion", 99);
        payload.put("publishedVersion", 99);
        payload.put("hasUnpublishedChanges", false);

        E2eResponse res = client.post("/rest/workflows", payload);
        assertEquals(200, res.status(), res.body());
        assertNotEquals("evil-forced-id", res.str("id"));
        assertEquals("demo-org", res.str("organizationId"));
        assertEquals("DRAFT", res.str("status"));
        assertEquals(1, res.intVal("draftVersion"));
        assertTrue(res.isNullOrMissing("publishedVersion"));
        assertEquals(Boolean.TRUE, res.boolVal("hasUnpublishedChanges"));
    }

    @Test
    @DisplayName("F1 Tier2: Update ignores client tampering of status, publishedVersion, draftVersion, and organizationId")
    void f1_tier2_updateIgnoresClientTamperingOfDraftPublishedStatusFields() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-UpdateTamper", List.of(dataTransformTask("t1", "v1"))));

        Map<String, Object> payload = new LinkedHashMap<>(
                manualWorkflowPayload("WF-UpdateTamper-2", List.of(dataTransformTask("t1", "v2"))));
        payload.put("organizationId", "platform-admin-org");
        payload.put("status", "PUBLISHED");
        payload.put("draftVersion", 500);
        payload.put("publishedVersion", 42);
        payload.put("hasUnpublishedChanges", false);

        E2eResponse res = client.put("/rest/workflows/" + wfId, payload);
        assertEquals(200, res.status(), res.body());
        assertEquals("demo-org", res.str("organizationId"));
        assertEquals("DRAFT", res.str("status"));
        assertEquals(2, res.intVal("draftVersion"));
        assertTrue(res.isNullOrMissing("publishedVersion"));
        assertEquals(Boolean.TRUE, res.boolVal("hasUnpublishedChanges"));
    }

    @Test
    @DisplayName("F1 Tier2: Create with malformed JSON body returns 400")
    void f1_tier2_createRejectsMalformedJsonPayloadWith400() {
        signInAsOrgAdmin(client);
        E2eResponse res = client.raw("POST", "/rest/workflows", "{invalid-json", Map.of(), Map.of(), true);
        assertEquals(400, res.status(), res.body());
        assertFalse(res.bodyContainsLower("exception"));
    }

    @Test
    @DisplayName("F1 Tier2: Create rejects blank workflow name or empty tasks list with 400")
    void f1_tier2_createRejectsEmptyTasksAndBlankNameWith400() {
        signInAsOrgAdmin(client);
        E2eResponse blankName = client.post("/rest/workflows",
                manualWorkflowPayload("   ", List.of(dataTransformTask("t1", "v1"))));
        assertEquals(400, blankName.status(), blankName.body());

        E2eResponse emptyTasks = client.post("/rest/workflows",
                manualWorkflowPayload("NoTasks", List.of()));
        assertEquals(400, emptyTasks.status(), emptyTasks.body());
    }

    @Test
    @DisplayName("F1 Tier2: Unpublish transitions PUBLISHED workflow back to DRAFT with publishedVersion=null and hasUnpublishedChanges=true")
    void f1_tier2_unpublishResetsStatusToDraftPublishedVersionNullAndDirtyTrue() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-UnpubFields", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        E2eResponse unpub = unpublishWorkflow(client, wfId, "Pause production");
        assertEquals(200, unpub.status(), unpub.body());
        assertEquals("DRAFT", unpub.str("status"));
        assertTrue(unpub.isNullOrMissing("publishedVersion"));
        assertEquals(Boolean.TRUE, unpub.boolVal("hasUnpublishedChanges"));
    }

    // =========================================================================
    // F3 — Tier 1 (Happy Path, >= 5)
    // =========================================================================

    @Test
    @DisplayName("F3 Tier1: Publishing creates immutable WorkflowVersion snapshot v1 with expected metadata")
    void f3_tier1_publishCreatesImmutablePublishedSnapshotV1() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-Snap1", List.of(dataTransformTask("t1", "alpha"))));

        E2eResponse pub = publishWorkflow(client, wfId, "Release alpha");
        assertEquals(200, pub.status(), pub.body());

        E2eResponse detail = client.get("/rest/workflows/" + wfId + "/versions/1");
        assertEquals(200, detail.status(), detail.body());
        assertEquals(1, detail.intVal("version"));
        assertEquals("PUBLISHED", detail.str("snapshotType"));
        assertEquals("WF-Snap1", detail.str("name"));
        assertEquals("Release alpha", detail.str("changeNote"));
        assertNotNull(detail.str("publishedAt"));
        assertEquals("orgadmin@workflow.local", detail.str("publishedByEmail"));
    }

    @Test
    @DisplayName("F3 Tier1: Second publish increments version monotonically to v2")
    void f3_tier1_secondPublishIncrementsMonotonicVersionToV2() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-Snap2", List.of(dataTransformTask("t1", "v1"))));
        assertEquals(200, publishWorkflow(client, wfId, "first").status());

        assertTrue(client.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("WF-Snap2-v2", List.of(dataTransformTask("t1", "v2")))).is2xx());
        E2eResponse pub2 = publishWorkflow(client, wfId, "second");

        assertEquals(200, pub2.status(), pub2.body());
        assertEquals(2, pub2.intVal("version.version"));
        assertEquals(2, pub2.intVal("workflow.publishedVersion"));
    }

    @Test
    @DisplayName("F3 Tier1: GET /workflows/{id}/versions returns summaries sorted by version DESC")
    void f3_tier1_versionsListReturnsSummariesSortedVersionDesc() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-Sort", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());
        assertTrue(client.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("WF-Sort-2", List.of(dataTransformTask("t1", "v2"), dataTransformTask("t2", "extra")))).is2xx());
        assertTrue(publishWorkflow(client, wfId, "v2").is2xx());

        E2eResponse list = client.get("/rest/workflows/" + wfId + "/versions");
        assertEquals(200, list.status(), list.body());
        JsonNode content = list.path("content");
        assertEquals(2, content.size());
        assertEquals(2, content.get(0).path("version").asInt());
        assertEquals(2, content.get(0).path("taskCount").asInt());
        assertEquals("MANUAL", content.get(0).path("triggerType").asText());
        assertEquals(1, content.get(1).path("version").asInt());
        assertEquals(1, content.get(1).path("taskCount").asInt());
    }

    @Test
    @DisplayName("F3 Tier1: GET /workflows/{id}/versions/{version} returns full snapshot including tasks, variables, and layout")
    void f3_tier1_versionDetailReturnsFullSnapshotWithTasksLayoutVariables() {
        signInAsOrgAdmin(client);
        Map<String, Object> payload = manualWorkflowPayload("WF-FullSnap", List.of(dataTransformTask("t1", "snap-val")));
        payload.put("layout", Map.of("t1", Map.of("x", 120.0, "y", 240.0, "displayName", "Extract")));
        payload.put("variables", Map.of("env", Map.of("name", "env", "type", "STRING", "value", "prod")));
        String wfId = createWorkflow(client, payload);
        assertTrue(publishWorkflow(client, wfId, "full").is2xx());

        E2eResponse detail = client.get("/rest/workflows/" + wfId + "/versions/1");
        assertEquals(200, detail.status(), detail.body());
        assertEquals("t1", detail.str("tasks[0].taskId"));
        assertEquals("snap-val", detail.str("tasks[0].parameters.inputData.marker"));
        assertEquals("Extract", detail.str("layout.t1.displayName"));
        assertEquals("prod", detail.str("variables.env.value"));
    }

    @Test
    @DisplayName("F3 Tier1: includeBackups query flag toggles PRE_RESTORE_BACKUP entries in version history")
    void f3_tier1_includeBackupsFilterControlsPreRestoreBackupVisibility() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-Backups", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());
        // Make draft dirty, then restore v1 to draft -> creates PRE_RESTORE_BACKUP as v2
        assertTrue(client.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("WF-Backups-Dirty", List.of(dataTransformTask("t1", "dirty")))).is2xx());
        assertTrue(restoreWorkflowVersion(client, wfId, 1, false, "rollback").is2xx());

        E2eResponse withBackups = client.get("/rest/workflows/" + wfId + "/versions?includeBackups=true");
        assertEquals(200, withBackups.status(), withBackups.body());
        assertEquals(2, withBackups.path("content").size());
        assertEquals("PRE_RESTORE_BACKUP", withBackups.str("content[0].snapshotType"));

        E2eResponse withoutBackups = client.get("/rest/workflows/" + wfId + "/versions?includeBackups=false");
        assertEquals(200, withoutBackups.status(), withoutBackups.body());
        assertEquals(1, withoutBackups.path("content").size());
        assertEquals("PUBLISHED", withoutBackups.str("content[0].snapshotType"));
    }

    // =========================================================================
    // F3 — Tier 2 (Boundary / Negative / Security, >= 5)
    // =========================================================================

    @Test
    @DisplayName("F3 Tier2: Subsequent draft edits do not mutate already-published v1 snapshot")
    void f3_tier2_subsequentDraftEditsDoNotMutatePublishedV1Snapshot() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-Immutable", List.of(dataTransformTask("t1", "frozen-v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        assertTrue(client.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("WF-MutatedDraft", List.of(dataTransformTask("t1", "changed-draft")))).is2xx());

        E2eResponse v1 = client.get("/rest/workflows/" + wfId + "/versions/1");
        assertEquals(200, v1.status());
        assertEquals("WF-Immutable", v1.str("name"));
        assertEquals("frozen-v1", v1.str("tasks[0].parameters.inputData.marker"));
    }

    @Test
    @DisplayName("F3 Tier2: Unpublishing preserves all immutable WorkflowVersion snapshots")
    void f3_tier2_unpublishPreservesAllImmutableVersionSnapshots() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-KeepHist", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());
        assertTrue(unpublishWorkflow(client, wfId, "take down").is2xx());

        E2eResponse versions = client.get("/rest/workflows/" + wfId + "/versions");
        assertEquals(200, versions.status());
        assertEquals(1, versions.path("content").size());
        assertEquals(1, versions.intVal("content[0].version"));
        assertEquals(200, client.get("/rest/workflows/" + wfId + "/versions/1").status());
    }

    @Test
    @DisplayName("F3 Tier2: Duplicate (organizationId, workflowDefinitionId, version) rejected by unique index")
    void f3_tier2_duplicateOrganizationWorkflowVersionRejectedByUniqueIndex() {
        if (isLiveMode()) {
            return;
        }
        WorkflowVersionRepository repo = bean(WorkflowVersionRepository.class);
        WorkflowVersion first = WorkflowVersion.builder()
                .organizationId("demo-org")
                .workflowDefinitionId("wf-dup-check")
                .version(1)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .name("First")
                .publishedAt(Instant.now())
                .build();
        repo.save(first);

        WorkflowVersion duplicate = WorkflowVersion.builder()
                .organizationId("demo-org")
                .workflowDefinitionId("wf-dup-check")
                .version(1)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .name("Duplicate")
                .publishedAt(Instant.now())
                .build();
        assertThrows(DuplicateKeyException.class, () -> repo.save(duplicate));
    }

    @Test
    @DisplayName("F3 Tier2: Requesting non-existent version detail returns 404")
    void f3_tier2_missingVersionNumberReturns404() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-MissingVer", List.of(dataTransformTask("t1", "v1"))));
        E2eResponse res = client.get("/rest/workflows/" + wfId + "/versions/999");
        assertEquals(404, res.status(), res.body());
    }

    @Test
    @DisplayName("F3 Tier2: Requesting non-numeric version path returns 400 without stack trace")
    void f3_tier2_nonNumericVersionPathReturns400() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-BadPath", List.of(dataTransformTask("t1", "v1"))));
        E2eResponse res = client.get("/rest/workflows/" + wfId + "/versions/not-a-number");
        assertEquals(400, res.status(), res.body());
        assertFalse(res.bodyContainsLower("stacktrace"));
    }

    // =========================================================================
    // F7 — Tier 1 (Happy Path, >= 5)
    // =========================================================================

    @Test
    @DisplayName("F7 Tier1: Publish accepts optional changeNote and persists it on WorkflowVersion")
    void f7_tier1_publishWithChangeNotePersistsNoteOnWorkflowVersion() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-Note", List.of(dataTransformTask("t1", "v1"))));
        E2eResponse pub = publishWorkflow(client, wfId, "Added validation step");

        assertEquals(200, pub.status(), pub.body());
        assertEquals("Added validation step", pub.str("version.changeNote"));
    }

    @Test
    @DisplayName("F7 Tier1: Unpublish transitions PUBLISHED workflow back to DRAFT and preserves draft content")
    void f7_tier1_unpublishTransitionsPublishedWorkflowBackToDraft() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-Unpub", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        E2eResponse unpub = unpublishWorkflow(client, wfId, "Maintenance");
        assertEquals(200, unpub.status(), unpub.body());
        assertEquals("DRAFT", unpub.str("status"));
        assertTrue(unpub.isNullOrMissing("publishedVersion"));
        assertEquals("WF-Unpub", unpub.str("name"));
    }

    @Test
    @DisplayName("F7 Tier1: Restore to draft (publish=false) updates draft without altering publishedVersion")
    void f7_tier1_restoreToDraftLeavesPublishedVersionUntouchedAndSetsDirty() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-RestoreDraft-v1", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        assertTrue(client.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("WF-RestoreDraft-v2", List.of(dataTransformTask("t1", "v2")))).is2xx());
        assertTrue(publishWorkflow(client, wfId, "v2").is2xx());

        E2eResponse restored = restoreWorkflowVersion(client, wfId, 1, false, "Stage v1 in draft");
        assertEquals(200, restored.status(), restored.body());
        assertEquals(1, restored.intVal("restoredFromVersion"));
        assertEquals(Boolean.FALSE, restored.boolVal("published"));
        assertEquals("WF-RestoreDraft-v1", restored.str("workflow.name"));
        assertEquals("PUBLISHED", restored.str("workflow.status"));
        assertEquals(2, restored.intVal("workflow.publishedVersion"));
        assertEquals(Boolean.TRUE, restored.boolVal("workflow.hasUnpublishedChanges"));
        assertTrue(restored.isNullOrMissing("publishedVersion"));
    }

    @Test
    @DisplayName("F7 Tier1: Restore and publish (publish=true) creates new PUBLISHED version with restoredFromVersion=1")
    void f7_tier1_restoreAndPublishCreatesNewPublishedVersionWithRestoredFromVersion() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-RestorePub-v1", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        assertTrue(client.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("WF-RestorePub-v2", List.of(dataTransformTask("t1", "v2")))).is2xx());
        assertTrue(publishWorkflow(client, wfId, "v2").is2xx());

        E2eResponse restored = restoreWorkflowVersion(client, wfId, 1, true, "Emergency rollback to v1");
        assertEquals(200, restored.status(), restored.body());
        assertEquals(1, restored.intVal("restoredFromVersion"));
        assertEquals(Boolean.TRUE, restored.boolVal("published"));
        assertEquals("PUBLISHED", restored.str("workflow.status"));
        assertEquals(3, restored.intVal("workflow.publishedVersion"));
        assertEquals(Boolean.FALSE, restored.boolVal("workflow.hasUnpublishedChanges"));
        assertEquals(3, restored.intVal("publishedVersion.version"));
        assertEquals(1, restored.intVal("publishedVersion.restoredFromVersion"));
        assertEquals("PUBLISHED", restored.str("publishedVersion.snapshotType"));
    }

    @Test
    @DisplayName("F7 Tier1: Restoring over a dirty draft saves PRE_RESTORE_BACKUP first")
    void f7_tier1_dirtyDraftCreatesPreRestoreBackupBeforeApplyingRestore() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-Backup-v1", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        assertTrue(client.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("WF-Backup-DirtyWIP", List.of(dataTransformTask("t1", "wip")))).is2xx());

        E2eResponse restored = restoreWorkflowVersion(client, wfId, 1, false, "Backup before restore");
        assertEquals(200, restored.status(), restored.body());
        assertFalse(restored.isNullOrMissing("backupVersion"));
        assertEquals("PRE_RESTORE_BACKUP", restored.str("backupVersion.snapshotType"));
        int backupVer = restored.intVal("backupVersion.version");

        E2eResponse backupDetail = client.get("/rest/workflows/" + wfId + "/versions/" + backupVer);
        assertEquals(200, backupDetail.status());
        assertEquals("WF-Backup-DirtyWIP", backupDetail.str("name"));
        assertEquals("wip", backupDetail.str("tasks[0].parameters.inputData.marker"));
    }

    // =========================================================================
    // F7 — Tier 2 (Boundary / Negative / Security, >= 5)
    // =========================================================================

    @Test
    @DisplayName("F7 Tier2: Restoring when draft is clean (hasUnpublishedChanges=false) skips redundant backup")
    void f7_tier2_cleanDraftDoesNotCreateRedundantPreRestoreBackup() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-Clean-v1", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());
        assertTrue(client.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("WF-Clean-v2", List.of(dataTransformTask("t1", "v2")))).is2xx());
        assertTrue(publishWorkflow(client, wfId, "v2").is2xx());

        E2eResponse restored = restoreWorkflowVersion(client, wfId, 1, false, "Restore on clean draft");
        assertEquals(200, restored.status(), restored.body());
        assertTrue(restored.isNullOrMissing("backupVersion"));
    }

    @Test
    @DisplayName("F7 Tier2: Restoring non-existent version returns 404")
    void f7_tier2_restoreNonExistentVersionReturns404() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-NoVer", List.of(dataTransformTask("t1", "v1"))));
        E2eResponse res = restoreWorkflowVersion(client, wfId, 77, false, "nope");
        assertEquals(404, res.status(), res.body());
    }

    @Test
    @DisplayName("F7 Tier2: Publish rejects changeNote exceeding 500 characters with 400")
    void f7_tier2_publishWithChangeNoteExceeding500CharsReturns400() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-LongNote", List.of(dataTransformTask("t1", "v1"))));
        String longNote = "x".repeat(501);
        E2eResponse res = publishWorkflow(client, wfId, longNote);
        assertEquals(400, res.status(), res.body());
    }

    @Test
    @DisplayName("F7 Tier2: Restore rejects changeNote exceeding 500 characters with 400")
    void f7_tier2_restoreWithChangeNoteExceeding500CharsReturns400() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-LongRestoreNote", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        String longNote = "y".repeat(501);
        E2eResponse res = restoreWorkflowVersion(client, wfId, 1, false, longNote);
        assertEquals(400, res.status(), res.body());
    }

    @Test
    @DisplayName("F7 Tier2: Restoring from a PRE_RESTORE_BACKUP snapshot recovers dirty WIP content")
    void f7_tier2_restorePreRestoreBackupSnapshotWorksAsExpected() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-RestoreBackup-v1", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());
        assertTrue(client.put("/rest/workflows/" + wfId,
                manualWorkflowPayload("WF-RestoreBackup-WIP", List.of(dataTransformTask("t1", "wip-gold")))).is2xx());

        E2eResponse firstRestore = restoreWorkflowVersion(client, wfId, 1, false, "to v1");
        assertEquals(200, firstRestore.status());
        int backupVersion = firstRestore.intVal("backupVersion.version");

        E2eResponse secondRestore = restoreWorkflowVersion(client, wfId, backupVersion, true, "recover WIP");
        assertEquals(200, secondRestore.status(), secondRestore.body());
        assertEquals("WF-RestoreBackup-WIP", secondRestore.str("workflow.name"));
        assertEquals("wip-gold", secondRestore.str("workflow.tasks[0].parameters.inputData.marker"));
        assertEquals("PUBLISHED", secondRestore.str("workflow.status"));
        assertEquals(backupVersion, secondRestore.intVal("publishedVersion.restoredFromVersion"));
    }
}
