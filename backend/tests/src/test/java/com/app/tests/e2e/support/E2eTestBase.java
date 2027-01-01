package com.app.tests.e2e.support;

import com.app.api.App;
import com.app.api.context.AuthContext;
import com.app.api.context.OrganizationContext;
import com.app.api.migration.DataMigrationStartupRunner;
import com.app.api.service.WorkflowSchedulerService;
import com.app.common.connector.ConnectorScope;
import com.app.persistence.connector.SystemConnectorManifestSeeder;
import com.app.persistence.entity.ConnectorManifestEntity;
import com.app.persistence.repository.ConnectorManifestRepository;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.TestContextManager;
import org.springframework.test.web.servlet.MockMvc;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Base class for opaque-box backend E2E suites ({@code *E2E.java}).
 *
 * <p>Selects {@link HttpE2eApiClient} when {@code E2E_API_BASE_URL} is non-blank,
 * otherwise boots a cached in-process {@code MockMvc} + {@code WorkflowEngine} harness
 * and resets in-memory repositories cleanly before every test.
 */
public abstract class E2eTestBase {

    private static final Object BOOTSTRAP_LOCK = new Object();
    private static volatile InProcessSpringBootstrap bootstrap;

    protected E2eApiClient client;

    protected boolean isLiveMode() {
        String baseUrl = resolveBaseUrl();
        return baseUrl != null && !baseUrl.isBlank();
    }

    private static String resolveBaseUrl() {
        String sys = System.getProperty("E2E_API_BASE_URL");
        if (sys != null && !sys.isBlank()) {
            return sys.trim();
        }
        String env = System.getenv("E2E_API_BASE_URL");
        return env != null ? env.trim() : "";
    }

    @BeforeEach
    void initHarness() throws Exception {
        String baseUrl = resolveBaseUrl();
        if (!baseUrl.isBlank()) {
            ObjectMapper mapper = new ObjectMapper()
                    .registerModule(new JavaTimeModule())
                    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
            this.client = new HttpE2eApiClient(baseUrl, mapper);
            return;
        }

        ensureInProcessBootstrapped();
        resetInProcessState();
        this.client = new MockMvcE2eApiClient(bootstrap.mockMvc, bootstrap.objectMapper);
    }

    @AfterEach
    void cleanupThreadLocals() {
        OrganizationContext.clear();
        AuthContext.clear();
    }

    private static void ensureInProcessBootstrapped() throws Exception {
        if (bootstrap != null) {
            return;
        }
        synchronized (BOOTSTRAP_LOCK) {
            if (bootstrap == null) {
                InProcessSpringBootstrap instance = new InProcessSpringBootstrap();
                TestContextManager manager = new TestContextManager(InProcessSpringBootstrap.class);
                manager.prepareTestInstance(instance);
                bootstrap = instance;
            }
        }
    }

    private static void resetInProcessState() {
        OrganizationContext.clear();
        AuthContext.clear();
        bootstrap.workflowSchedulerService.shutdown();
        bootstrap.repositoryFactory.clearAll();
        bootstrap.dataMigrationStartupRunner.runMigrations();
        bootstrap.connectorManifestSeeder.seedSystemManifests();

        // Ensure at least two connector manifests exist even if classpath resource scan finds none
        if (bootstrap.connectorManifestRepository.count() == 0) {
            ConnectorManifestEntity src = new ConnectorManifestEntity();
            src.setConnectorId("e2e-source-connector");
            src.setDisplayName("E2E Source Connector");
            src.setScope(ConnectorScope.SYSTEM);
            src.setEnabled(true);
            bootstrap.connectorManifestRepository.save(src);

            ConnectorManifestEntity dst = new ConnectorManifestEntity();
            dst.setConnectorId("e2e-dest-connector");
            dst.setDisplayName("E2E Dest Connector");
            dst.setScope(ConnectorScope.SYSTEM);
            dst.setEnabled(true);
            bootstrap.connectorManifestRepository.save(dst);
        }

        bootstrap.workflowSchedulerService.loadSchedules();
    }

    protected <T> T bean(Class<T> type) {
        if (isLiveMode()) {
            return null;
        }
        return bootstrap.applicationContext.getBean(type);
    }

    protected InMemoryMongoRepositoryFactory repositoryFactory() {
        return isLiveMode() ? null : bootstrap.repositoryFactory;
    }

    // -------------------------------------------------------------------------
    // Auth & Organization Opaque-Box Helpers
    // -------------------------------------------------------------------------

    protected E2eResponse signInAsOrgAdmin(E2eApiClient targetClient) {
        E2eResponse res = targetClient.demoSignIn("org-admin");
        assertTrue(res.is2xx(), "Expected org-admin demo sign-in 2xx, got " + res.status() + ": " + res.body());
        return res;
    }

    protected E2eResponse signInAsPlatformAdmin(E2eApiClient targetClient) {
        E2eResponse res = targetClient.demoSignIn("admin");
        assertTrue(res.is2xx(), "Expected admin demo sign-in 2xx, got " + res.status() + ": " + res.body());
        return res;
    }

    protected E2eResponse signInAsMember(E2eApiClient targetClient) {
        E2eResponse res = targetClient.demoSignIn("user");
        assertTrue(res.is2xx(), "Expected user demo sign-in 2xx, got " + res.status() + ": " + res.body());
        return res;
    }

    /**
     * Creates a new isolated tenant organization via platform admin and switches the given
     * admin client's active session organization to the newly created organization.
     */
    protected String createIsolatedOrgAndSwitch(E2eApiClient adminClient, String orgName) {
        E2eResponse created = adminClient.createOrganization(orgName);
        assertTrue(created.is2xx(), "Create org failed: " + created.status() + " " + created.body());
        String orgId = created.str("id");
        E2eResponse switched = adminClient.switchOrganization(orgId);
        assertTrue(switched.is2xx(), "Switch org failed: " + switched.status() + " " + switched.body());
        return orgId;
    }

    protected String createWorkflow(E2eApiClient targetClient, Map<String, Object> payload) {
        E2eResponse res = targetClient.post("/rest/workflows", payload);
        assertTrue(res.is2xx(), "Create workflow failed (" + res.status() + "): " + res.body());
        return res.str("id");
    }

    protected E2eResponse publishWorkflow(E2eApiClient targetClient, String workflowId, String changeNote) {
        Map<String, Object> body = changeNote != null ? Map.of("changeNote", changeNote) : Map.of();
        return targetClient.post("/rest/workflows/" + workflowId + "/publish", body);
    }

    protected E2eResponse unpublishWorkflow(E2eApiClient targetClient, String workflowId, String note) {
        Map<String, Object> body = note != null ? Map.of("note", note) : Map.of();
        return targetClient.post("/rest/workflows/" + workflowId + "/unpublish", body);
    }

    protected E2eResponse restoreWorkflowVersion(
            E2eApiClient targetClient,
            String workflowId,
            int version,
            boolean publish,
            String changeNote) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("publish", publish);
        if (changeNote != null) {
            body.put("changeNote", changeNote);
        }
        return targetClient.post("/rest/workflows/" + workflowId + "/versions/" + version + "/restore", body);
    }

    protected String firstConnectorId(E2eApiClient targetClient) {
        E2eResponse connectors = targetClient.get("/rest/connectors");
        assertEquals(200, connectors.status(), connectors.body());
        assertTrue(connectors.json().isArray() && connectors.json().size() > 0,
                "Expected non-empty connector array from /rest/connectors, got: " + connectors.body());
        String connectorId = connectors.str("[0].connectorId");
        assertNotNull(connectorId, "Connector item missing connectorId: " + connectors.body());
        return connectorId;
    }

    // -------------------------------------------------------------------------
    // Polling Helpers (Zero Fixed Sleeps)
    // -------------------------------------------------------------------------

    protected E2eResponse awaitExecutionTerminalOrPaused(
            E2eApiClient targetClient,
            String executionId,
            Duration timeout) {
        Instant deadline = Instant.now().plus(timeout);
        E2eResponse latest = null;
        while (Instant.now().isBefore(deadline)) {
            latest = targetClient.get("/rest/executions/" + executionId);
            if (latest.is2xx()) {
                String status = latest.str("status");
                if ("COMPLETED".equals(status) || "FAILED".equals(status) || "PAUSED".equals(status)) {
                    return latest;
                }
            }
            try {
                Thread.sleep(25L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw new AssertionError("Execution " + executionId + " did not settle within " + timeout
                + ". Last response: " + (latest != null ? latest.body() : "null"));
    }

    protected void pollUntil(Duration timeout, String description, BooleanSupplier condition) {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(25L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        assertTrue(condition.getAsBoolean(), "Condition timed out after " + timeout + ": " + description);
    }

    // -------------------------------------------------------------------------
    // Workflow Payload Builders
    // -------------------------------------------------------------------------

    protected Map<String, Object> dataTransformTask(String taskId, String valueLiteral) {
        return dataTransformTask(taskId, Map.of("marker", valueLiteral), "$.marker", null);
    }

    protected Map<String, Object> dataTransformTask(
            String taskId,
            Object inputData,
            String jsonPathExpression,
            String nextTaskId) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "DATA_TRANSFORM");
        params.put("operation", "JSON_EXTRACT");
        params.put("inputData", inputData);
        params.put("expression", jsonPathExpression);

        Map<String, Object> task = new LinkedHashMap<>();
        task.put("taskId", taskId);
        task.put("type", "DATA_TRANSFORM");
        task.put("parameters", params);
        if (nextTaskId != null) {
            task.put("nextTaskId", nextTaskId);
        }
        return task;
    }

    protected Map<String, Object> humanApprovalTask(
            String taskId,
            String title,
            String approvedNextTaskId,
            String rejectedNextTaskId) {
        Map<String, Object> approve = new LinkedHashMap<>();
        approve.put("id", "approve");
        approve.put("label", "Approve");
        approve.put("outcome", "APPROVED");
        if (approvedNextTaskId != null) {
            approve.put("nextTaskId", approvedNextTaskId);
        }

        Map<String, Object> reject = new LinkedHashMap<>();
        reject.put("id", "reject");
        reject.put("label", "Reject");
        reject.put("outcome", "REJECTED");
        if (rejectedNextTaskId != null) {
            reject.put("nextTaskId", rejectedNextTaskId);
        }

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "HUMAN_TASK");
        params.put("title", title);
        params.put("assignee", ""); // explicit unassigned approval; actor must still be an organization member
        params.put("actions", List.of(approve, reject));

        Map<String, Object> task = new LinkedHashMap<>();
        task.put("taskId", taskId);
        task.put("type", "HUMAN_TASK");
        task.put("parameters", params);
        return task;
    }

    protected Map<String, Object> waitTask(String taskId, long durationMs, String nextTaskId) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "WAIT");
        params.put("duration", durationMs);

        Map<String, Object> task = new LinkedHashMap<>();
        task.put("taskId", taskId);
        task.put("type", "WAIT");
        task.put("parameters", params);
        if (nextTaskId != null) {
            task.put("nextTaskId", nextTaskId);
        }
        return task;
    }

    protected Map<String, Object> manualWorkflowPayload(String name, List<Map<String, Object>> tasks) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("tasks", tasks);
        payload.put("trigger", Map.of("type", "MANUAL"));
        return payload;
    }

    protected Map<String, Object> webhookWorkflowPayload(
            String name,
            List<Map<String, Object>> tasks,
            String verificationMode,
            String secret) {
        Map<String, Object> inbound = new LinkedHashMap<>();
        inbound.put("verificationMode", verificationMode);
        if (secret != null) {
            inbound.put("secret", secret);
        }
        inbound.put("headerName", "X-Webhook-Signature");
        inbound.put("ignoreDuplicates", false);

        Map<String, Object> webhook = new LinkedHashMap<>();
        webhook.put("deliveryMode", "PASSIVE");
        webhook.put("active", true);
        webhook.put("inbound", inbound);

        Map<String, Object> trigger = new LinkedHashMap<>();
        trigger.put("type", "WEBHOOK");
        trigger.put("webhook", webhook);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("tasks", tasks);
        payload.put("trigger", trigger);
        return payload;
    }

    protected Map<String, Object> formWorkflowPayload(
            String name,
            String slug,
            boolean active,
            List<Map<String, Object>> tasks) {
        Map<String, Object> field = Map.of(
                "key", "customerName",
                "label", "Customer Name",
                "type", "TEXT",
                "required", true);
        Map<String, Object> page = Map.of(
                "id", "landing",
                "title", "Intake",
                "fields", List.of(field));
        Map<String, Object> landingPage = Map.of("pages", List.of(page));

        Map<String, Object> form = new LinkedHashMap<>();
        form.put("active", active);
        form.put("slug", slug);
        form.put("landingPage", landingPage);
        form.put("authMode", "PUBLIC");

        Map<String, Object> trigger = new LinkedHashMap<>();
        trigger.put("type", "FORM");
        trigger.put("form", form);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("tasks", tasks);
        payload.put("trigger", trigger);
        return payload;
    }

    protected Map<String, Object> mcpWorkflowPayload(
            String name,
            String toolName,
            String responseTaskId,
            List<Map<String, Object>> tasks) {
        Map<String, Object> mcp = new LinkedHashMap<>();
        mcp.put("toolName", toolName);
        mcp.put("description", "E2E MCP tool " + toolName);
        mcp.put("active", true);
        if (responseTaskId != null) {
            mcp.put("responseMode", "TASK_OUTPUT");
            mcp.put("responseTaskId", responseTaskId);
        } else {
            mcp.put("responseMode", "EXECUTION_ID");
        }

        Map<String, Object> trigger = new LinkedHashMap<>();
        trigger.put("type", "MCP");
        trigger.put("mcp", mcp);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("tasks", tasks);
        payload.put("trigger", trigger);
        return payload;
    }

    protected Map<String, Object> scheduleWorkflowPayload(
            String name,
            String cronExpression,
            List<Map<String, Object>> tasks) {
        Map<String, Object> schedule = new LinkedHashMap<>();
        schedule.put("cronExpression", cronExpression);
        schedule.put("timezone", "UTC");
        schedule.put("active", true);

        Map<String, Object> trigger = new LinkedHashMap<>();
        trigger.put("type", "SCHEDULE");
        trigger.put("schedule", schedule);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("tasks", tasks);
        payload.put("trigger", trigger);
        return payload;
    }

    protected Map<String, Object> pollWorkflowPayload(
            String name,
            String url,
            Map<String, String> headers,
            List<Map<String, Object>> tasks) {
        Map<String, Object> schedule = new LinkedHashMap<>();
        schedule.put("mode", "FIXED_INTERVAL");
        schedule.put("intervalSeconds", 300);

        Map<String, Object> http = new LinkedHashMap<>();
        http.put("url", url);
        http.put("method", "GET");
        if (headers != null) {
            http.put("headers", headers);
        }

        Map<String, Object> poll = new LinkedHashMap<>();
        poll.put("active", true);
        poll.put("schedule", schedule);
        poll.put("http", http);

        Map<String, Object> trigger = new LinkedHashMap<>();
        trigger.put("type", "POLL");
        trigger.put("poll", poll);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("tasks", tasks);
        payload.put("trigger", trigger);
        return payload;
    }

    protected String computeHmacSha256Hex(String secret, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] raw = mac.doFinal(body.getBytes(StandardCharsets.UTF_8));
            return "sha256=" + HexFormat.of().formatHex(raw);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed computing HMAC-SHA256", ex);
        }
    }

    @SpringBootTest(
            classes = {App.class, InProcessE2eHarnessConfig.class},
            webEnvironment = SpringBootTest.WebEnvironment.MOCK,
            properties = {
                    "workflow.persistence.enabled=false",
                    "workflow.messaging.enabled=false",
                    "workflow.execution-events.enabled=false",
                    "workflow.crypto.encryption-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
                    "workflow.auth.mode=demo",
                    "workflow.auth.cookie.secure=false",
                    "workflow.ratelimit.enabled=false",
                    "workflow.security.enabled=true",
                    "grpc.server.port=-1",
                    "spring.main.allow-bean-definition-overriding=true",
                    "spring.autoconfigure.exclude="
                            + "org.springframework.boot.autoconfigure.mongo.MongoAutoConfiguration,"
                            + "org.springframework.boot.autoconfigure.data.mongo.MongoDataAutoConfiguration,"
                            + "org.springframework.boot.autoconfigure.data.mongo.MongoRepositoriesAutoConfiguration,"
                            + "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,"
                            + "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration,"
                            + "org.springframework.boot.autoconfigure.data.redis.RedisReactiveAutoConfiguration,"
                            + "org.springframework.boot.autoconfigure.amqp.RabbitAutoConfiguration,"
                            + "net.devh.boot.grpc.client.autoconfigure.GrpcClientAutoConfiguration,"
                            + "net.devh.boot.grpc.client.autoconfigure.GrpcClientHealthAutoConfiguration,"
                            + "net.devh.boot.grpc.client.autoconfigure.GrpcClientMetricAutoConfiguration,"
                            + "net.devh.boot.grpc.client.autoconfigure.GrpcClientMicrometerTraceAutoConfiguration,"
                            + "net.devh.boot.grpc.client.autoconfigure.GrpcClientSecurityAutoConfiguration,"
                            + "net.devh.boot.grpc.client.autoconfigure.GrpcDiscoveryClientAutoConfiguration"
            }
    )
    @AutoConfigureMockMvc
    static class InProcessSpringBootstrap {

        @Autowired
        ApplicationContext applicationContext;

        @Autowired
        MockMvc mockMvc;

        @Autowired
        ObjectMapper objectMapper;

        @Autowired
        InMemoryMongoRepositoryFactory repositoryFactory;

        @Autowired
        DataMigrationStartupRunner dataMigrationStartupRunner;

        @Autowired
        SystemConnectorManifestSeeder connectorManifestSeeder;

        @Autowired
        ConnectorManifestRepository connectorManifestRepository;

        @Autowired
        WorkflowSchedulerService workflowSchedulerService;
    }
}
