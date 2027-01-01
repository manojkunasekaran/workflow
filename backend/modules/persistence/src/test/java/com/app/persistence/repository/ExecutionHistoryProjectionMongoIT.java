package com.app.persistence.repository;

import com.app.common.constant.CollectionNames;
import com.app.common.constant.WorkflowExecutionStatus;
import com.app.common.model.ExecutionListSummary;
import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import org.bson.BsonDocument;
import org.bson.BsonString;
import org.bson.BsonValue;
import com.mongodb.client.MongoClients;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;

import java.time.Instant;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ExecutionHistoryProjectionMongoIT {
    @Test
    void realRepositoryReturnsOnlyTenantRootMetadataWithStablePageAndClosedProjection() {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        assertTrue(Integer.parseInt(port) > 0 && Integer.parseInt(port) <= 65535);
        var uri = new ConnectionString("mongodb://127.0.0.1:" + port
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                + "&connectTimeoutMS=5000&socketTimeoutMS=10000");
        var observedFind = new AtomicReference<BsonDocument>();
        var settings = MongoClientSettings.builder().applyConnectionString(uri)
                .addCommandListener(new CommandListener() {
                    @Override
                    public void commandStarted(CommandStartedEvent event) {
                        var command = event.getCommand();
                        if ("find".equals(event.getCommandName())
                                && command.containsKey("find")
                                && CollectionNames.WORKFLOW_EXECUTIONS.equals(command.getString("find").getValue())
                                && command.containsKey("projection")) {
                            // Command events may expose a driver-owned pooled BSON buffer.
                            // Materialize it while the callback still owns valid bytes.
                            observedFind.compareAndSet(null, BsonDocument.parse(command.toJson()));
                        }
                    }
                }).build();
        try (var client = MongoClients.create(settings)) {
            var hello = client.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            String name = "wap_qa_execution_history_" + UUID.randomUUID().toString().replace("-", "");
            var db = client.getDatabase(name);
            try {
                var rows = db.getCollection(CollectionNames.WORKFLOW_EXECUTIONS);
                rows.createIndex(new Document("organizationId", 1).append("targetTaskId", 1)
                        .append("startTime", -1).append("_id", -1),
                        new IndexOptions().name("execution_history_org_root_start_id"));
                Date same = Date.from(Instant.parse("2026-12-31T10:00:00Z"));
                rows.insertMany(List.of(
                        row("exec-a", "org-1", same),
                        row("exec-b", "org-1", same).append("targetTaskId", null),
                        row("exec-old", "org-1", Date.from(same.toInstant().minusSeconds(1))),
                        row("exec-foreign", "org-2", same),
                        row("exec-test", "org-1", same).append("targetTaskId", "task-1")));
                var repo = new MongoRepositoryFactory(new MongoTemplate(client, name))
                        .getRepository(WorkflowExecutionRepository.class);
                var sort = Sort.by(Sort.Direction.DESC, "startTime", "_id");
                var first = repo.findHistorySummaries("org-1", PageRequest.of(0, 2, sort));
                assertEquals(3L, first.getTotalElements());
                assertEquals(List.of("exec-b", "exec-a"), first.getContent().stream().map(ExecutionListSummary::id).toList());

                // Verify the actual scalar-fixture query plan before deliberately introducing
                // malformed arrays (which turn an otherwise valid compound index multikey).
                var command = observedFind.get();
                assertNotNull(command);
                assertEquals("execution_history_org_root_start_id", command.getString("hint").getValue());
                assertEquals(new BsonDocument("startTime", new org.bson.BsonInt32(-1))
                        .append("_id", new org.bson.BsonInt32(-1)), command.getDocument("sort"));
                var explainFind = new BsonDocument("find", new BsonString(CollectionNames.WORKFLOW_EXECUTIONS));
                for (String field : List.of("filter", "projection", "sort", "hint", "collation", "skip", "limit")) {
                    if (command.containsKey(field)) explainFind.put(field, command.get(field));
                }
                var plan = db.runCommand(new BsonDocument("explain", explainFind)
                                .append("verbosity", new BsonString("queryPlanner")), BsonDocument.class)
                        .getDocument("queryPlanner").getDocument("winningPlan");
                assertTrue(hasScalarHistoryIndexScan(plan), "Expected named, non-multikey history index scan");
                assertFalse(hasStage(plan, "SORT"), "History must not require a blocking sort on scalar data");
                assertFalse(hasStage(plan, "COLLSCAN"), "History must not scan the collection");

                rows.insertMany(List.of(
                        row("exec-array", List.of("org-1", "org-2"), same),
                        row("exec-target-array", "org-1", same).append("targetTaskId", Arrays.asList((Object) null))));
                var afterMalformed = repo.findHistorySummaries("org-1", PageRequest.of(0, 2, sort));
                assertEquals(3L, afterMalformed.getTotalElements());
                assertEquals(List.of("exec-b", "exec-a"), afterMalformed.getContent().stream().map(ExecutionListSummary::id).toList());
                assertEquals(List.of("exec-old"), repo.findHistorySummaries("org-1", PageRequest.of(1, 2, sort))
                        .getContent().stream().map(ExecutionListSummary::id).toList());
                var result = first.getContent().getFirst();
                assertEquals(WorkflowExecutionStatus.FAILED, result.status());
                assertEquals(same.toInstant(), result.startTime());
                assertEquals("failed-step", result.taskExecutionSummaries().getFirst().taskDefinitionId());
                // Distinct closed DTO with no raw entity fields or nested task execution ID.
                assertEquals(List.of("id", "workflowId", "workflowDefinitionId", "workflowVersion", "triggeredBy",
                                "status", "startTime", "endTime", "currentTaskId", "nextTaskId", "taskExecutionSummaries"),
                        Arrays.stream(ExecutionListSummary.class.getRecordComponents()).map(c -> c.getName()).toList());
                assertEquals(List.of("taskDefinitionId", "status"),
                        Arrays.stream(ExecutionListSummary.TaskSummary.class.getRecordComponents()).map(c -> c.getName()).toList());
                assertEquals(List.of("exec-foreign"), repo.findHistorySummaries("org-2", PageRequest.of(0, 10, sort))
                        .getContent().stream().map(ExecutionListSummary::id).toList());
                assertTrue(repo.findHistorySummaries("missing-org", PageRequest.of(0, 10, sort)).isEmpty());
                // Observe the actual driver command, not just the DTO after mapping.
                var projection = command.getDocument("projection");
                assertNotNull(projection);
                assertEquals(Set.of("_id", "workflowId", "workflowDefinitionId", "workflowVersion", "triggeredBy",
                        "status", "startTime", "endTime", "currentTaskId", "nextTaskId",
                        "taskExecutionSummaries.taskDefinitionId", "taskExecutionSummaries.status"), projection.keySet());
                assertTrue(projection.values().stream().allMatch(value -> value.isInt32() && value.asInt32().getValue() == 1));
                // Prove protected data exists in the underlying fixture, without exposing it via the repository projection.
                var stored = rows.find(new Document("_id", "exec-b")).first();
                assertNotNull(stored);
                assertTrue(stored.containsKey("taskOutputs"));
                assertTrue(stored.containsKey("triggerInputs"));

                // A hidden managed index must not silently fall back to another index or scan.
                db.runCommand(new Document("collMod", CollectionNames.WORKFLOW_EXECUTIONS)
                        .append("index", new Document("name", "execution_history_org_root_start_id").append("hidden", true)));
                assertThrows(RuntimeException.class,
                        () -> repo.findHistorySummaries("org-1", PageRequest.of(0, 2, sort)));
            } finally {
                db.drop();
            }
        }
    }

    private static boolean hasStage(BsonValue value, String stage) {
        if (value.isDocument()) {
            var doc = value.asDocument();
            if (doc.containsKey("stage") && doc.get("stage").isString()
                    && stage.equals(doc.getString("stage").getValue())) return true;
            return doc.values().stream().anyMatch(child -> hasStage(child, stage));
        }
        return value.isArray() && value.asArray().stream().anyMatch(child -> hasStage(child, stage));
    }

    private static boolean hasScalarHistoryIndexScan(BsonValue value) {
        if (value.isDocument()) {
            var doc = value.asDocument();
            if (doc.containsKey("stage") && doc.get("stage").isString()
                    && "IXSCAN".equals(doc.getString("stage").getValue())
                    && doc.containsKey("indexName") && doc.get("indexName").isString()
                    && "execution_history_org_root_start_id".equals(doc.getString("indexName").getValue())
                    && doc.containsKey("isMultiKey") && doc.get("isMultiKey").isBoolean()
                    && !doc.getBoolean("isMultiKey").getValue()) return true;
            return doc.values().stream().anyMatch(ExecutionHistoryProjectionMongoIT::hasScalarHistoryIndexScan);
        }
        return value.isArray() && value.asArray().stream().anyMatch(ExecutionHistoryProjectionMongoIT::hasScalarHistoryIndexScan);
    }

    private static Document row(String id, Object organization, Date start) {
        return new Document("_id", id).append("organizationId", organization)
                .append("workflowId", "wf").append("workflowDefinitionId", "wf").append("workflowVersion", 1)
                .append("status", "FAILED").append("triggeredBy", "MANUAL").append("startTime", start)
                .append("triggerInputs", new Document("secret", "private-input"))
                .append("taskOutputs", new Document("secret-shape", "private-output"))
                .append("taskExecutionSummaries", List.of(new Document("taskExecutionId", "private-task-attempt")
                        .append("taskDefinitionId", "failed-step").append("status", "FAILED").append("extra", "private-extra")));
    }
}
