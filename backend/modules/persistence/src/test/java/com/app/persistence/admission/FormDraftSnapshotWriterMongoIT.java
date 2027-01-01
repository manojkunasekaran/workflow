package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.mongodb.ConnectionString;
import com.mongodb.client.MongoClients;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

class FormDraftSnapshotWriterMongoIT {
    @Test
    void onlyCoordinatedExactSourceCanInsertAndPriorGraphSurvivesDraftEdit() {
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
            String dbName = "wap_qa_test_draft_" + UUID.randomUUID().toString().replace("-", "");
            var db = client.getDatabase(dbName);
            Instant now = Instant.parse("2027-01-01T10:00:00Z");
            ObjectId actor = new ObjectId(), orgId = new ObjectId(), wfId = new ObjectId();
            String hash = "a".repeat(64), org = orgId.toHexString(), workflow = wfId.toHexString();
            String registration = UUID.randomUUID().toString(), pin = UUID.randomUUID().toString();
            var context = new SourceAuthorityPreparation.BoundContext(actor, org, hash);
            var writer = new TestFormDraftSnapshotWriter(client, dbName);
            var runner = new AdmissionTransactionRunner(client, Clock.fixed(now, ZoneOffset.UTC),
                    new AdmissionTransactionRunner.Limits(2, 2, Duration.ofSeconds(20)));
            try {
                for (String collection : List.of(CollectionNames.AUTH_SESSIONS, CollectionNames.USER_ACCOUNTS,
                        CollectionNames.ORGANIZATIONS, CollectionNames.ORGANIZATION_MEMBERSHIPS,
                        CollectionNames.WORKFLOW_DEFINITIONS, CollectionNames.FORM_REGISTRATIONS,
                        CollectionNames.WORKFLOW_VERSIONS, ScopedSourceWriteFence.COLLECTION,
                        TestFormDraftSnapshotWriter.COLLECTION)) db.createCollection(collection);
                var members = db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS);
                members.createIndex(new Document("userId", 1).append("organizationId", 1),
                        new IndexOptions().name(SourceAuthorityPreparation.MEMBER_INDEX).unique(true));
                members.insertOne(new Document("_id", new ObjectId()).append("userId", actor)
                        .append("organizationId", org).append("role", "ORGANIZATION_ADMIN"));
                db.getCollection(CollectionNames.AUTH_SESSIONS).insertOne(new Document("_id", hash)
                        .append("userId", actor).append("activeOrganizationId", org).append("authenticationProtocol", "OIDC_ID_TOKEN_V1")
                        .append("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001")
                        .append("expiresAt", Date.from(now.plusSeconds(120))));
                db.getCollection(CollectionNames.USER_ACCOUNTS).insertOne(new Document("_id", actor)
                        .append("signInMethod", "OAUTH").append("authenticationProtocol", "OIDC_ID_TOKEN_V1")
                        .append("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001").append("platformAdmin", false));
                db.getCollection(CollectionNames.ORGANIZATIONS).insertOne(new Document("_id", orgId));
                var drafts = db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS);
                drafts.insertOne(new Document("_id", wfId).append("organizationId", org).append("status", "PUBLISHED")
                        .append("publishedVersion", 2).append("draftVersion", 7).append("name", "Original draft")
                        .append("trigger", new Document("type", "FORM").append("form",
                                new Document("active", true).append("slug", "intake")))
                        .append("tasks", List.of(new Document("taskId", "t1"))));
                var registrations = db.getCollection(CollectionNames.FORM_REGISTRATIONS);
                registrations.insertOne(new Document("_id", registration).append("organizationId", org)
                        .append("workflowDefinitionId", workflow).append("environment", "TEST").append("active", true)
                        .append("slug", "intake-test").append("updatedAt", Date.from(now))
                        .append("sourceDraftVersion", 7).append("sessionSigningSecret", "fixture-secret"));
                var snapshots = db.getCollection(TestFormDraftSnapshotWriter.COLLECTION);
                snapshots.insertOne(new Document("_id", TestFormDraftSnapshotWriter.SCHEMA_ID)
                        .append("protocol", 1).append("state", "SNAPSHOT_SCHEMA"));
                var guards = db.getCollection(ScopedSourceWriteFence.COLLECTION);
                guards.insertMany(List.of(guard("actor:" + actor.toHexString()), guard("org:" + org)));

                assertInstanceOf(AdmissionTransactionRunner.Failed.class,
                        runner.run((session, at) -> writer.capture(session, context, workflow, registration, pin, at)));
                assertNull(snapshots.find(eq("_id", pin)).first());

                // Isolated fixture only. Production has no READY provisioning.
                guards.updateMany(new Document(), set("state", "READY"));
                var result = runner.run((session, at) -> writer.capture(session, context, workflow, registration, pin, at));
                assertInstanceOf(AdmissionTransactionRunner.Committed.class, result);
                var snapshot = snapshots.find(eq("_id", pin)).first();
                assertNotNull(snapshot);
                assertEquals("Original draft", snapshot.getString("name"));
                assertEquals(7, snapshot.getInteger("sourceDraftVersion"));
                assertFalse(snapshot.containsKey("sessionSigningSecret"));
                assertFalse(snapshot.containsKey("version"));
                assertEquals(0L, db.getCollection(CollectionNames.WORKFLOW_VERSIONS).countDocuments());

                // Snapshot stays unchanged; stale candidate revision cannot be used to capture a new pin.
                drafts.updateOne(eq("_id", wfId), new Document("$set",
                        new Document("draftVersion", 8).append("name", "Edited draft")));
                String stale = UUID.randomUUID().toString();
                assertInstanceOf(AdmissionTransactionRunner.Failed.class,
                        runner.run((session, at) -> writer.capture(session, context, workflow, registration, stale, at)));
                assertNull(snapshots.find(eq("_id", stale)).first());
                assertEquals("Original draft", snapshots.find(eq("_id", pin)).first().getString("name"));

                // Even a coordinated new candidate cannot overwrite the old opaque pin.
                registrations.updateOne(eq("_id", registration), set("sourceDraftVersion", 8));
                assertInstanceOf(AdmissionTransactionRunner.Failed.class,
                        runner.run((session, at) -> writer.capture(session, context, workflow, registration, pin, at)));
                assertEquals("Original draft", snapshots.find(eq("_id", pin)).first().getString("name"));
                assertEquals(2L, snapshots.countDocuments()); // one schema marker + one immutable graph
            } finally { db.drop(); }
        }
    }

    private static Document guard(String scope) {
        return new Document("_id", scope).append("state", "PREPARED").append("protocol", 1)
                .append("authorityRevision", 1L).append("serialization", 0L);
    }
}
