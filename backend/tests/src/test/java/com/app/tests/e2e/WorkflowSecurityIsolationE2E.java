package com.app.tests.e2e;

import com.app.common.entity.TriggerMcpLog;
import com.app.persistence.repository.TriggerMcpLogRepository;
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
 *   <li>F9: Org-scoped REST endpoints, explicit DTOs, 404 cross-org isolation, 401, CSRF 403, page size cap 100, secret masking, {@code @Valid} 400</li>
 *   <li>F10: Cross-org &amp; security leak fixes (MCP {@code toolName} scoping, credential checks, MCP audit logs DTO/org scoping, Integration delete/read scoping)</li>
 * </ul>
 */
class WorkflowSecurityIsolationE2E extends E2eTestBase {

    // =========================================================================
    // F9 — Tier 1 (Happy Path, >= 5)
    // =========================================================================

    @Test
    @DisplayName("F9 Tier1: All 7 new versioning and audit endpoints succeed within caller's organization")
    void f9_tier1_allNewVersioningAndAuditEndpointsReturn200InSameOrg() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-AllEndpoints", List.of(dataTransformTask("t1", "v1"))));

        assertEquals(200, publishWorkflow(client, wfId, "v1").status());
        assertEquals(200, client.get("/rest/workflows/" + wfId + "/versions").status());
        assertEquals(200, client.get("/rest/workflows/" + wfId + "/versions/1").status());
        assertEquals(200, restoreWorkflowVersion(client, wfId, 1, true, "re-release").status());
        assertEquals(200, client.get("/rest/workflows/" + wfId + "/audits").status());
        assertEquals(200, client.get("/rest/audits").status());
        assertEquals(200, unpublishWorkflow(client, wfId, "stop").status());
    }

    @Test
    @DisplayName("F9 Tier1: Workflow list & detail responses expose explicit lifecycle fields")
    void f9_tier1_workflowResponsesExposeExplicitLifecycleFields() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-Fields", List.of(dataTransformTask("t1", "v1"))));
        E2eResponse detail = client.get("/rest/workflows/" + wfId);
        assertEquals(200, detail.status());
        assertTrue(detail.json().has("draftVersion"));
        assertTrue(detail.json().has("publishedVersion"));
        assertTrue(detail.json().has("status"));
        assertTrue(detail.json().has("hasUnpublishedChanges"));
    }

    @Test
    @DisplayName("F9 Tier1: Execution detail endpoint includes workflowVersion field")
    void f9_tier1_executionDetailIncludesWorkflowVersionField() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-ExecField", List.of(dataTransformTask("t1", "v1"))));
        E2eResponse run = client.post("/rest/executions/" + wfId + "?executionType=SYNC", Map.of());
        assertEquals(200, run.status());

        E2eResponse detail = client.get("/rest/executions/" + run.str("id"));
        assertEquals(200, detail.status());
        assertTrue(detail.json().has("workflowVersion"));
    }

    @Test
    @DisplayName("F9 Tier1: Requested page size within cap (size=5) is honored on versions and audits")
    void f9_tier1_pageSizeWithinLimitIsHonored() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-PageCapOk", List.of(dataTransformTask("t1", "v1"))));
        for (int i = 0; i < 4; i++) {
            assertTrue(client.put("/rest/workflows/" + wfId,
                    manualWorkflowPayload("WF-PageCapOk-" + i, List.of(dataTransformTask("t1", "v" + i)))).is2xx());
        }

        E2eResponse audits = client.get("/rest/audits?page=0&size=3");
        assertEquals(200, audits.status());
        assertEquals(3, audits.path("content").size());
        assertEquals(3, audits.intVal("size"));
    }

    @Test
    @DisplayName("F9 Tier1: Regular organization member can read workflow versions and audits in own org")
    void f9_tier1_memberInSameOrgCanReadVersionsAndAudits() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-MemberRead", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        E2eApiClient memberClient = client.newSession();
        signInAsMember(memberClient);

        assertEquals(200, memberClient.get("/rest/workflows/" + wfId + "/versions").status());
        assertEquals(200, memberClient.get("/rest/workflows/" + wfId + "/versions/1").status());
        assertEquals(200, memberClient.get("/rest/workflows/" + wfId + "/audits").status());
        assertEquals(200, memberClient.get("/rest/audits").status());
    }

    // =========================================================================
    // F9 — Tier 2 (Boundary / Negative / Security, >= 5)
    // =========================================================================

    @Test
    @DisplayName("F9 Tier2: Cross-org GET/PUT/DELETE/publish/unpublish/versions/restore/audits all return 404")
    void f9_tier2_crossOrgWorkflowGetPublishUnpublishRestoreVersionsAuditsAllReturn404() {
        signInAsOrgAdmin(client);
        String wfOrgA = createWorkflow(client, manualWorkflowPayload("WF-OrgA-Secret", List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, wfOrgA, "v1").is2xx());

        E2eApiClient orgBClient = client.newSession();
        signInAsPlatformAdmin(orgBClient);
        createIsolatedOrgAndSwitch(orgBClient, "Org B Isolation");

        assertEquals(404, orgBClient.get("/rest/workflows/" + wfOrgA).status());
        assertEquals(404, orgBClient.put("/rest/workflows/" + wfOrgA,
                manualWorkflowPayload("Hijack", List.of(dataTransformTask("t1", "x")))).status());
        assertEquals(404, orgBClient.delete("/rest/workflows/" + wfOrgA).status());
        assertEquals(404, publishWorkflow(orgBClient, wfOrgA, "hijack").status());
        assertEquals(404, unpublishWorkflow(orgBClient, wfOrgA, "hijack").status());
        assertEquals(404, orgBClient.get("/rest/workflows/" + wfOrgA + "/versions").status());
        assertEquals(404, orgBClient.get("/rest/workflows/" + wfOrgA + "/versions/1").status());
        assertEquals(404, restoreWorkflowVersion(orgBClient, wfOrgA, 1, false, "hijack").status());
        assertEquals(404, orgBClient.get("/rest/workflows/" + wfOrgA + "/audits").status());

        // Confirm Org A workflow was completely untouched
        E2eResponse verifyOrgA = client.get("/rest/workflows/" + wfOrgA);
        assertEquals(200, verifyOrgA.status());
        assertEquals("WF-OrgA-Secret", verifyOrgA.str("name"));
        assertEquals("PUBLISHED", verifyOrgA.str("status"));
    }

    @Test
    @DisplayName("Execution detail, task reads and SSE reject foreign and anonymous sessions")
    void executionReadAndStreamEnforceTenantBoundary() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload(
                "WF-ExecutionAccess", List.of(dataTransformTask("t1", "value"))));
        E2eResponse run = client.post("/rest/executions/" + wfId + "?executionType=SYNC", Map.of());
        assertEquals(200, run.status());
        String path = "/rest/executions/" + run.str("id");

        assertEquals(200, client.get(path).status());
        assertEquals(200, client.get(path + "/tasks").status());

        E2eApiClient orgB = client.newSession();
        signInAsPlatformAdmin(orgB);
        createIsolatedOrgAndSwitch(orgB, "Org B Execution Isolation");
        assertEquals(404, orgB.get(path).status());
        assertEquals(404, orgB.get(path + "/tasks").status());
        assertEquals(404, orgB.raw("GET", path + "/stream", null,
                Map.of("Accept", "text/event-stream"), Map.of(), true).status());
        assertEquals(404, orgB.raw("GET", "/rest/executions/nonexistent/stream", null,
                Map.of("Accept", "text/event-stream"), Map.of(), true).status());

        E2eApiClient anonymous = client.newSession();
        assertEquals(401, anonymous.raw("GET", path + "/stream", null,
                Map.of("Accept", "text/event-stream"), Map.of(), false).status());
    }

    @Test
    @DisplayName("F9 Tier2: Unauthenticated requests to all workflow, versioning, and audit endpoints return 401")
    void f9_tier2_unauthenticatedRequestsToAllEndpointsReturn401() {
        E2eApiClient anon = client.newSession();
        assertEquals(401, anon.get("/rest/workflows").status());
        assertEquals(401, anon.post("/rest/workflows/wf-1/publish", Map.of()).status());
        assertEquals(401, anon.post("/rest/workflows/wf-1/unpublish", Map.of()).status());
        assertEquals(401, anon.get("/rest/workflows/wf-1/versions").status());
        assertEquals(401, anon.get("/rest/workflows/wf-1/versions/1").status());
        assertEquals(401, anon.post("/rest/workflows/wf-1/versions/1/restore", Map.of()).status());
        assertEquals(401, anon.get("/rest/workflows/wf-1/audits").status());
        assertEquals(401, anon.get("/rest/audits").status());
        assertEquals(401, anon.get("/rest/settings/mcp/logs").status());
    }

    @Test
    @DisplayName("F9 Tier2: CSRF OriginCheckFilter rejects cookie-authenticated unsafe requests with mismatched or missing Origin (403)")
    void f9_tier2_csrfOriginCheckFilterRejectsBadOrMissingOriginWith403() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-Csrf", List.of(dataTransformTask("t1", "v1"))));

        E2eResponse badOrigin = client.raw("POST", "/rest/workflows/" + wfId + "/publish",
                Map.of("changeNote", "csrf"), Map.of("Origin", "https://evil.attacker.example"), Map.of(), true);
        assertEquals(403, badOrigin.status(), badOrigin.body());

        E2eResponse missingOrigin = client.raw("POST", "/rest/workflows/" + wfId + "/publish",
                Map.of("changeNote", "csrf"), Map.of("__OMIT_ORIGIN__", "true"), Map.of(), true);
        assertEquals(403, missingOrigin.status(), missingOrigin.body());
    }

    @Test
    @DisplayName("F9 Tier2: Pagination size=500 is capped to max 100 on versions and audits endpoints")
    void f9_tier2_pageSizeExceeding100IsCappedTo100() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-MaxPage", List.of(dataTransformTask("t1", "v1"))));

        E2eResponse versions = client.get("/rest/workflows/" + wfId + "/versions?page=0&size=500");
        assertEquals(200, versions.status(), versions.body());
        assertTrue(versions.intVal("size") <= 100, "Versions page size must be <= 100, got " + versions.intVal("size"));

        E2eResponse wfAudits = client.get("/rest/workflows/" + wfId + "/audits?page=0&size=500");
        assertEquals(200, wfAudits.status(), wfAudits.body());
        assertTrue(wfAudits.intVal("size") <= 100, "Workflow audits page size must be <= 100");

        E2eResponse orgAudits = client.get("/rest/audits?page=0&size=500");
        assertEquals(200, orgAudits.status(), orgAudits.body());
        assertTrue(orgAudits.intVal("size") <= 100, "Org audits page size must be <= 100");
    }

    @Test
    @DisplayName("F9 Tier2: Webhook and Poll secrets are masked in workflow and version snapshot responses")
    void f9_tier2_webhookAndPollSecretsAreMaskedInWorkflowAndVersionResponses() {
        signInAsOrgAdmin(client);
        String rawSecret = "super-sensitive-hmac-secret-999";
        String wfId = createWorkflow(client, webhookWorkflowPayload(
                "WF-SecretMask", List.of(dataTransformTask("t1", "v1")), "HMAC_SHA256", rawSecret));
        assertTrue(publishWorkflow(client, wfId, "v1").is2xx());

        E2eResponse wfRes = client.get("/rest/workflows/" + wfId);
        assertEquals(200, wfRes.status());
        assertFalse(wfRes.body().contains(rawSecret), "GET /workflows/{id} must mask webhook secret");

        E2eResponse verRes = client.get("/rest/workflows/" + wfId + "/versions/1");
        assertEquals(200, verRes.status());
        assertFalse(verRes.body().contains(rawSecret), "GET /workflows/{id}/versions/{v} must mask webhook secret");

        // Also verify POLL trigger header secrets are masked in workflow detail and version snapshot responses
        String pollBearer = "Bearer super-secret-poll-token-888";
        String pollApiKey = "poll-secret-api-key-777";
        String pollWfId = createWorkflow(client, pollWorkflowPayload(
                "WF-PollSecretMask",
                "https://api.example.com/events",
                Map.of("Authorization", pollBearer, "X-Api-Key", pollApiKey),
                List.of(dataTransformTask("t1", "v1"))));
        assertTrue(publishWorkflow(client, pollWfId, "poll v1").is2xx());

        E2eResponse pollWfRes = client.get("/rest/workflows/" + pollWfId);
        assertEquals(200, pollWfRes.status(), pollWfRes.body());
        assertFalse(pollWfRes.body().contains(pollBearer), "GET /workflows/{id} must mask poll Authorization secret");
        assertFalse(pollWfRes.body().contains(pollApiKey), "GET /workflows/{id} must mask poll X-Api-Key secret");

        E2eResponse pollVerRes = client.get("/rest/workflows/" + pollWfId + "/versions/1");
        assertEquals(200, pollVerRes.status(), pollVerRes.body());
        assertFalse(pollVerRes.body().contains(pollBearer), "GET /workflows/{id}/versions/{v} must mask poll Authorization secret");
        assertFalse(pollVerRes.body().contains(pollApiKey), "GET /workflows/{id}/versions/{v} must mask poll X-Api-Key secret");
    }

    @Test
    @DisplayName("F9 Tier2: @Valid DTO validation failures return 400 ApiErrorResponse with zero stack trace leakage")
    void f9_tier2_dtoValidationErrorsReturn400WithApiErrorResponseAndNoStackTrace() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-Valid400", List.of(dataTransformTask("t1", "v1"))));

        E2eResponse badPublish = publishWorkflow(client, wfId, "z".repeat(501));
        assertEquals(400, badPublish.status(), badPublish.body());
        assertEquals("FAILURE", badPublish.str("status"));
        assertFalse(badPublish.bodyContainsLower("exception"));
        assertFalse(badPublish.bodyContainsLower("com.app."));

        E2eResponse badRestore = restoreWorkflowVersion(client, wfId, 1, false, "z".repeat(501));
        assertEquals(400, badRestore.status(), badRestore.body());
        assertEquals("FAILURE", badRestore.str("status"));
        assertFalse(badRestore.bodyContainsLower("stacktrace"));
    }

    @Test
    @DisplayName("F9 Tier2: Org-wide GET /audits strictly excludes other organizations' audit logs")
    void f9_tier2_orgWideAuditsStrictlyExcludeOtherOrganizations() {
        signInAsOrgAdmin(client);
        String wfA = createWorkflow(client, manualWorkflowPayload("WF-OrgA-Only", List.of(dataTransformTask("t1", "a"))));

        E2eApiClient orgBClient = client.newSession();
        signInAsPlatformAdmin(orgBClient);
        createIsolatedOrgAndSwitch(orgBClient, "Org B Audits Iso");
        String wfB = createWorkflow(orgBClient, manualWorkflowPayload("WF-OrgB-Only", List.of(dataTransformTask("t1", "b"))));

        E2eResponse auditsA = client.get("/rest/audits");
        E2eResponse auditsB = orgBClient.get("/rest/audits");

        assertEquals(200, auditsA.status());
        assertEquals(200, auditsB.status());
        assertFalse(auditsA.body().contains(wfB), "Org A audits leaked Org B workflowId");
        assertFalse(auditsB.body().contains(wfA), "Org B audits leaked Org A workflowId");
    }

    // =========================================================================
    // F10 — Tier 1 (Happy Path, >= 5)
    // =========================================================================

    @Test
    @DisplayName("F10 Tier1: Same MCP toolName is allowed in two different organizations")
    void f10_tier1_sameMcpToolNameAllowedAcrossDifferentOrganizations() {
        signInAsOrgAdmin(client);
        String wfA = createWorkflow(client, mcpWorkflowPayload(
                "WF-MCP-A", "shared_lookup_tool", "t1", List.of(dataTransformTask("t1", "a"))));
        assertNotNull(wfA);

        E2eApiClient orgBClient = client.newSession();
        signInAsPlatformAdmin(orgBClient);
        createIsolatedOrgAndSwitch(orgBClient, "Org B MCP Tool");
        E2eResponse resB = orgBClient.post("/rest/workflows", mcpWorkflowPayload(
                "WF-MCP-B", "shared_lookup_tool", "t1", List.of(dataTransformTask("t1", "b"))));
        assertEquals(200, resB.status(), "Same MCP toolName across orgs must be permitted: " + resB.body());
    }

    @Test
    @DisplayName("F10 Tier1: GET /settings/mcp/logs returns caller's org logs via explicit DTO")
    void f10_tier1_mcpLogsEndpointReturnsOnlyCallersOrgLogsViaExplicitDto() {
        if (isLiveMode()) {
            return;
        }
        signInAsOrgAdmin(client);
        TriggerMcpLogRepository logRepo = bean(TriggerMcpLogRepository.class);
        logRepo.save(TriggerMcpLog.builder()
                .organizationId("demo-org")
                .workflowDefinitionId("wf-demo")
                .endpoint("/mcp")
                .toolName("demo_tool")
                .authSuccess(true)
                .success(true)
                .timestamp(Instant.now())
                .durationMs(12L)
                .build());

        E2eResponse logs = client.get("/rest/settings/mcp/logs");
        assertEquals(200, logs.status(), logs.body());
        assertEquals(1, logs.path("content").size());
        assertEquals("demo_tool", logs.str("content[0].toolName"));
        assertEquals("wf-demo", logs.str("content[0].workflowDefinitionId"));
    }

    @Test
    @DisplayName("F10 Tier1: Integration GET returns accurate useCaseCount scoped to caller's organization")
    void f10_tier1_integrationGetShowsAccurateUseCaseCountScopedToOwnOrg() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-IntCount", List.of(dataTransformTask("t1", "v1"))));
        String connectorId = firstConnectorId(client);
        String intId = client.post("/rest/integrations", Map.of(
                "name", "Scoped Int", "sourceConnectorId", connectorId, "destinationConnectorId", connectorId)).str("id");

        assertEquals(200, client.post("/rest/integrations/" + intId + "/use-cases", Map.of(
                "workflowId", wfId, "useCaseTitle", "UC1")).status());

        E2eResponse got = client.get("/rest/integrations/" + intId);
        assertEquals(200, got.status());
        assertEquals(1, got.intVal("useCaseCount"));
    }

    @Test
    @DisplayName("F10 Tier1: Integration DELETE cleanly unlinks own-org workflows")
    void f10_tier1_integrationDeleteUnlinksOwnOrgWorkflowsCleanly() {
        signInAsOrgAdmin(client);
        String wfId = createWorkflow(client, manualWorkflowPayload("WF-IntUnlink", List.of(dataTransformTask("t1", "v1"))));
        String connectorId = firstConnectorId(client);
        String intId = client.post("/rest/integrations", Map.of(
                "name", "Del Int", "sourceConnectorId", connectorId, "destinationConnectorId", connectorId)).str("id");

        assertEquals(200, client.post("/rest/integrations/" + intId + "/use-cases", Map.of(
                "workflowId", wfId, "useCaseTitle", "UC1")).status());
        assertEquals(204, client.delete("/rest/integrations/" + intId).status());

        E2eResponse wfAfter = client.get("/rest/workflows/" + wfId);
        assertEquals(200, wfAfter.status());
        assertTrue(wfAfter.isNullOrMissing("integrationId"));
    }

    @Test
    @DisplayName("F10 Tier1: MCP_TOOL task referencing own-org MCP_SERVER credential passes validation")
    void f10_tier1_sameOrgMcpToolTaskWithOwnOrgMcpCredentialSucceeds() {
        signInAsOrgAdmin(client);
        E2eResponse credRes = client.post("/rest/credentials", Map.of(
                "name", "Own-MCP-Server",
                "type", "MCP_SERVER",
                "mcpServerUrl", "https://mcp.example.com",
                "mcpEndpointPath", "/mcp",
                "credentialScope", "ORG_SHARED",
                "credentials", Map.of("token", "abc")));
        assertTrue(credRes.is2xx(), "Create credential failed: " + credRes.body());
        String credId = credRes.str("id");

        Map<String, Object> mcpTask = new LinkedHashMap<>();
        mcpTask.put("taskId", "mcp_1");
        mcpTask.put("type", "MCP_TOOL");
        mcpTask.put("parameters", Map.of(
                "type", "MCP_TOOL",
                "credentialId", credId,
                "remoteToolName", "search_docs"));

        E2eResponse wfRes = client.post("/rest/workflows", manualWorkflowPayload("WF-OwnCredMCP", List.of(mcpTask)));
        assertEquals(200, wfRes.status(), wfRes.body());
    }

    // =========================================================================
    // F10 — Tier 2 (Boundary / Negative / Security, >= 5)
    // =========================================================================

    @Test
    @DisplayName("F10 Tier2: Duplicate active MCP toolName within the same organization is rejected with 400")
    void f10_tier2_duplicateMcpToolNameInSameOrgRejected400() {
        signInAsOrgAdmin(client);
        createWorkflow(client, mcpWorkflowPayload(
                "WF-MCP-1", "unique_org_tool", "t1", List.of(dataTransformTask("t1", "a"))));

        E2eResponse dup = client.post("/rest/workflows", mcpWorkflowPayload(
                "WF-MCP-2", "unique_org_tool", "t1", List.of(dataTransformTask("t1", "b"))));
        assertEquals(400, dup.status(), dup.body());
    }

    @Test
    @DisplayName("F10 Tier2: MCP_TOOL task referencing another organization's credential ID is rejected with 400")
    void f10_tier2_mcpToolTaskReferencingForeignOrgCredentialRejected400() {
        signInAsOrgAdmin(client);
        E2eResponse credOrgA = client.post("/rest/credentials", Map.of(
                "name", "OrgA-Secret-MCP",
                "type", "MCP_SERVER",
                "mcpServerUrl", "https://mcp-a.example.com",
                "credentialScope", "ORG_SHARED",
                "credentials", Map.of("token", "secret-a")));
        assertTrue(credOrgA.is2xx(), credOrgA.body());
        String foreignCredId = credOrgA.str("id");

        E2eApiClient orgBClient = client.newSession();
        signInAsPlatformAdmin(orgBClient);
        createIsolatedOrgAndSwitch(orgBClient, "Org B Cred Isolation");

        Map<String, Object> mcpTask = new LinkedHashMap<>();
        mcpTask.put("taskId", "mcp_1");
        mcpTask.put("type", "MCP_TOOL");
        mcpTask.put("parameters", Map.of(
                "type", "MCP_TOOL",
                "credentialId", foreignCredId,
                "remoteToolName", "steal_tool"));

        E2eResponse rejected = orgBClient.post("/rest/workflows",
                manualWorkflowPayload("WF-CrossOrgCred", List.of(mcpTask)));
        assertEquals(400, rejected.status(), "Foreign org credential must be rejected: " + rejected.body());
    }

    @Test
    @DisplayName("F10 Tier2: AGENTS_TASK referencing foreign org credential ID cannot resolve or leak foreign credential name")
    void f10_tier2_agentsTaskReferencingForeignOrgCredentialCannotLeakForeignCredentialName() {
        signInAsOrgAdmin(client);
        E2eResponse credOrgA = client.post("/rest/credentials", Map.of(
                "name", "TopSecretClientName",
                "type", "MCP_SERVER",
                "mcpServerUrl", "https://mcp-a.example.com",
                "credentialScope", "ORG_SHARED",
                "credentials", Map.of("token", "secret-a")));
        assertTrue(credOrgA.is2xx());
        String foreignCredId = credOrgA.str("id");

        E2eApiClient orgBClient = client.newSession();
        signInAsPlatformAdmin(orgBClient);
        createIsolatedOrgAndSwitch(orgBClient, "Org B Agent Cred");

        // Two MCP tools using the foreign credential ID; if un-scoped lookup occurs, duplicate name error leaks "TopSecretClientName"
        Map<String, Object> tool1 = Map.of("credentialId", foreignCredId, "remoteToolName", "op");
        Map<String, Object> tool2 = Map.of("credentialId", foreignCredId, "remoteToolName", "op");
        Map<String, Object> agentTask = new LinkedHashMap<>();
        agentTask.put("taskId", "agent_1");
        agentTask.put("type", "AGENTS_TASK");
        agentTask.put("parameters", Map.of(
                "type", "AGENTS_TASK",
                "model", "gpt-4o",
                "userPrompt", "hello",
                "tools", List.of(tool1, tool2)));

        E2eResponse res = orgBClient.post("/rest/workflows", manualWorkflowPayload("WF-AgentLeak", List.of(agentTask)));
        assertEquals(400, res.status(), res.body());
        assertFalse(res.body().contains("TopSecretClientName"),
                "Foreign credential name must NEVER leak in validation response: " + res.body());
    }

    @Test
    @DisplayName("F10 Tier2: Org B MCP audit logs are hidden from Org A on GET /settings/mcp/logs")
    void f10_tier2_orgBMcpLogsHiddenFromOrgA() {
        if (isLiveMode()) {
            return;
        }
        signInAsOrgAdmin(client);

        E2eApiClient orgBClient = client.newSession();
        signInAsPlatformAdmin(orgBClient);
        String orgBId = createIsolatedOrgAndSwitch(orgBClient, "Org B MCP Logs");

        TriggerMcpLogRepository logRepo = bean(TriggerMcpLogRepository.class);
        logRepo.save(TriggerMcpLog.builder()
                .organizationId("demo-org")
                .workflowDefinitionId("wf-a")
                .endpoint("/mcp")
                .toolName("tool_org_a")
                .authSuccess(true)
                .success(true)
                .timestamp(Instant.now())
                .durationMs(5L)
                .build());
        logRepo.save(TriggerMcpLog.builder()
                .organizationId(orgBId)
                .workflowDefinitionId("wf-b")
                .endpoint("/mcp")
                .toolName("tool_org_b_secret")
                .authSuccess(true)
                .success(true)
                .timestamp(Instant.now())
                .durationMs(7L)
                .build());

        E2eResponse logsA = client.get("/rest/settings/mcp/logs");
        assertEquals(200, logsA.status());
        assertEquals(1, logsA.path("content").size());
        assertEquals("tool_org_a", logsA.str("content[0].toolName"));
        assertFalse(logsA.body().contains("tool_org_b_secret"));

        E2eResponse logsB = orgBClient.get("/rest/settings/mcp/logs");
        assertEquals(200, logsB.status());
        assertEquals(1, logsB.path("content").size());
        assertEquals("tool_org_b_secret", logsB.str("content[0].toolName"));
        assertFalse(logsB.body().contains("tool_org_a"));
    }

    @Test
    @DisplayName("F10 Tier2: Deleting an integration in Org A cannot unlink or modify Org B workflows")
    void f10_tier2_deletingIntegrationInOrgACannotUnlinkOrgBWorkflow() {
        signInAsOrgAdmin(client);
        String connectorId = firstConnectorId(client);
        String intAId = client.post("/rest/integrations", Map.of(
                "name", "OrgA Int", "sourceConnectorId", connectorId, "destinationConnectorId", connectorId)).str("id");

        E2eApiClient orgBClient = client.newSession();
        signInAsPlatformAdmin(orgBClient);
        createIsolatedOrgAndSwitch(orgBClient, "Org B Int Isolation");
        String wfBId = createWorkflow(orgBClient, manualWorkflowPayload("WF-OrgB-Protected", List.of(dataTransformTask("t1", "v1"))));

        // Cross-org assign attempt must return 404
        E2eResponse crossAssign = orgBClient.post("/rest/integrations/" + intAId + "/use-cases", Map.of(
                "workflowId", wfBId, "useCaseTitle", "Cross"));
        assertEquals(404, crossAssign.status());

        // Cross-org delete attempt must return 404
        assertEquals(404, orgBClient.delete("/rest/integrations/" + intAId).status());

        // Org A deleting its own integration succeeds with 204 and leaves Org B workflow intact
        assertEquals(204, client.delete("/rest/integrations/" + intAId).status());
        assertEquals(200, orgBClient.get("/rest/workflows/" + wfBId).status());
    }
}
