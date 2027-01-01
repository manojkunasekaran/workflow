package com.app.persistence.repository;

import com.app.common.constant.CollectionNames;
import com.app.common.constant.ExecutionProtocol;
import com.app.common.constant.WorkflowExecutionStatus;
import com.app.common.entity.WorkflowExecution;
import com.mongodb.ConnectionString;
import com.mongodb.client.MongoClients;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class LegacyExecutionIsolationMongoIT {

    @Test
    void actualRepositoryRejectsUntaggedNativeMalformedAndMixedRootsWithoutMutatingThem() {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        assertTrue(Integer.parseInt(port) > 0 && Integer.parseInt(port) <= 65535);
        var uri = new ConnectionString("mongodb://127.0.0.1:" + port
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                + "&connectTimeoutMS=5000&socketTimeoutMS=10000");
        try (var client = MongoClients.create(uri)) {
            var hello = client.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            String name = "wap_qa_legacy_worker_" + UUID.randomUUID().toString().replace("-", "");
            var db = client.getDatabase(name);
            try {
                var rows = db.getCollection(CollectionNames.WORKFLOW_EXECUTIONS);
                var repo = new MongoRepositoryFactory(new MongoTemplate(client, name))
                        .getRepository(WorkflowExecutionRepository.class);
                var demo = new WorkflowExecution();
                demo.setOrganizationId("demo-org");
                demo.setExecutionProtocol(ExecutionProtocol.LEGACY_V1);
                demo.setStatus(WorkflowExecutionStatus.QUEUED);
                String demoId = repo.save(demo).getId();

                var denied = new ArrayList<Document>();
                denied.add(row("not-tagged", "QUEUED"));
                denied.add(row("durable-root", "QUEUED")
                        .append(ExecutionProtocol.FIELD, ExecutionProtocol.NATIVE_DURABLE_V1)
                        .append("admissionId", "f".repeat(64)).append("workerFence", 0L).append("wakeGeneration", 0L));
                denied.add(row("durable-pause", "PAUSED").append(ExecutionProtocol.FIELD, ExecutionProtocol.NATIVE_DURABLE_V1));
                denied.add(row("unknown-protocol", "QUEUED").append(ExecutionProtocol.FIELD, "UNKNOWN"));
                denied.add(row("case-mismatch", "QUEUED").append(ExecutionProtocol.FIELD, "legacy_v1"));
                denied.add(row("null-protocol", "QUEUED").append(ExecutionProtocol.FIELD, null));
                denied.add(row("array-protocol", "QUEUED").append(ExecutionProtocol.FIELD, List.of(ExecutionProtocol.LEGACY_V1)));
                denied.add(tagged("mixed-null", "QUEUED").append("admissionId", null));
                denied.add(tagged("mixed-native", "PAUSED").append("nativeAttemptState", "CLAIMED"));
                denied.add(tagged("mixed-admitted-graph", "QUEUED").append("admittedGraphProtocol", 1));
                denied.add(tagged("mixed-worker", "QUEUED").append("workerFence", 0L));
                denied.add(tagged("mixed-wake", "PAUSED").append("wakeGeneration", 0L));
                denied.add(tagged("mixed-pool", "PAUSED").append("pool", "PRODUCTION"));
                denied.add(tagged("mixed-slot", "PAUSED").append("concurrencySlotEpoch", 1L));
                denied.add(tagged("array-status", List.of("QUEUED")));
                denied.add(tagged("array-org", "PAUSED").append("organizationId", List.of("demo-org")));
                denied.add(tagged("missing-org", "QUEUED").append("organizationId", null));
                rows.insertMany(denied);

                for (Document original : denied) {
                    String id = original.getString("_id");
                    assertTrue(repo.findLegacyById(id).isEmpty(), id);
                    assertTrue(repo.findLegacyByIdAndOrganizationId(id, "demo-org").isEmpty(), id);
                    assertEquals(0L, repo.claimLegacyRunning(id, "demo-org", WorkflowExecutionStatus.QUEUED), id);
                    assertEquals(0L, repo.claimLegacyRunning(id, "demo-org", WorkflowExecutionStatus.PAUSED), id);
                    assertEquals(0L, repo.queueLegacyContinuation(id, "demo-org", "step"), id);
                    assertEquals(original, rows.find(new Document("_id", id)).first(), id);
                }

                assertEquals(ExecutionProtocol.LEGACY_V1, repo.findLegacyById(demoId).orElseThrow().getExecutionProtocol());
                assertTrue(repo.findLegacyByIdAndOrganizationId(demoId, "foreign-org").isEmpty());
                assertEquals(0L, repo.claimLegacyRunning(demoId, "foreign-org", WorkflowExecutionStatus.QUEUED));
                assertEquals(1L, repo.claimLegacyRunning(demoId, "demo-org", WorkflowExecutionStatus.QUEUED));
                assertEquals(0L, repo.claimLegacyRunning(demoId, "demo-org", WorkflowExecutionStatus.QUEUED));
                assertEquals(WorkflowExecutionStatus.RUNNING,
                        repo.findLegacyByIdAndOrganizationId(demoId, "demo-org").orElseThrow().getStatus());

                rows.insertMany(List.of(tagged("legacy-pause", "PAUSED"),
                        tagged("legacy-array-node", "PAUSED").append("currentTaskId", List.of("step"))));
                assertEquals(0L, repo.queueLegacyContinuation("legacy-array-node", "demo-org", "step"));
                assertEquals(0L, repo.queueLegacyContinuation("legacy-pause", "foreign-org", "step"));
                assertEquals(0L, repo.queueLegacyContinuation("legacy-pause", "demo-org", "stale-step"));
                assertEquals(1L, repo.queueLegacyContinuation("legacy-pause", "demo-org", "step"));
                assertEquals(0L, repo.queueLegacyContinuation("legacy-pause", "demo-org", "step"));
                assertEquals(WorkflowExecutionStatus.QUEUED, repo.findLegacyById("legacy-pause").orElseThrow().getStatus());
            } finally {
                db.drop();
            }
        }
    }

    private static Document row(String id, Object status) {
        return new Document("_id", id).append("organizationId", "demo-org").append("status", status)
                .append("currentTaskId", "step").append("endTime", Date.from(Instant.parse("2027-01-01T00:00:00Z")));
    }

    private static Document tagged(String id, Object status) {
        return row(id, status).append(ExecutionProtocol.FIELD, ExecutionProtocol.LEGACY_V1);
    }
}
