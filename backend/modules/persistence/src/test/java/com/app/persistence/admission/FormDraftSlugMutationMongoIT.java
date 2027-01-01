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

class FormDraftSlugMutationMongoIT {
    @Test
    void actualDraftAndRegistrationMutateTogetherWithImmutableAuditAndAbortAfterLateFailure() {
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
            String name = "wap_qa_test_slug_" + UUID.randomUUID().toString().replace("-", "");
            var db = client.getDatabase(name);
            Instant oldTime = Instant.parse("2027-01-01T10:00:00Z"), now = oldTime.plusSeconds(1);
            ObjectId actor = new ObjectId(), orgId = new ObjectId(), wfId = new ObjectId();
            String org = orgId.toHexString(), workflow = wfId.toHexString(), hash = "a".repeat(64);
            String registrationId = UUID.randomUUID().toString(), prodId = UUID.randomUUID().toString();
            UUID operation = UUID.randomUUID();
            var context = new SourceAuthorityPreparation.BoundContext(actor, org, hash);
            byte[] key = new byte[32]; // loopback-only fixture, never operator key
            var limits = new AdmissionTransactionRunner.Limits(2, 2, Duration.ofSeconds(20));
            var writer = new TestFormDraftSlugMutation(client, name, Clock.fixed(now, ZoneOffset.UTC), limits, key);
            var command = new TestFormDraftSlugMutation.Command(context, workflow, registrationId,
                    7, oldTime, "new-form", operation);
            try {
                for (String collection : List.of(CollectionNames.AUTH_SESSIONS, CollectionNames.USER_ACCOUNTS,
                        CollectionNames.ORGANIZATIONS, CollectionNames.ORGANIZATION_MEMBERSHIPS,
                        CollectionNames.WORKFLOW_DEFINITIONS, CollectionNames.FORM_REGISTRATIONS,
                        CollectionNames.WORKFLOW_VERSIONS, ScopedSourceWriteFence.COLLECTION,
                        AcceptedRootPublication.SCHEMA, AcceptedRootPublication.JOURNAL, AcceptedRootPublication.DELIVERY,
                        CollectionNames.TEST_FORM_DRAFT_SNAPSHOTS))
                    db.createCollection(collection);

                var memberships = db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS);
                memberships.createIndex(new Document("userId", 1).append("organizationId", 1),
                        new IndexOptions().name(SourceAuthorityPreparation.MEMBER_INDEX).unique(true));
                memberships.insertOne(new Document("_id", new ObjectId()).append("userId", actor)
                        .append("organizationId", org).append("role", "ORGANIZATION_ADMIN"));
                var sessions = db.getCollection(CollectionNames.AUTH_SESSIONS);
                sessions.insertOne(new Document("_id", hash).append("userId", actor)
                        .append("activeOrganizationId", org).append("authenticationProtocol", "OIDC_ID_TOKEN_V1")
                        .append("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001").append("expiresAt", Date.from(now.plusSeconds(60))));
                db.getCollection(CollectionNames.USER_ACCOUNTS).insertOne(new Document("_id", actor)
                        .append("signInMethod", "OAUTH").append("authenticationProtocol", "OIDC_ID_TOKEN_V1")
                        .append("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001").append("platformAdmin", false));
                db.getCollection(CollectionNames.ORGANIZATIONS).insertOne(new Document("_id", orgId));

                var drafts = db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS);
                var draft = new Document("_id", wfId).append("organizationId", org).append("status", "PUBLISHED")
                        .append("publishedVersion", 2).append("draftVersion", 7).append("name", "private workflow name")
                        .append("hasUnpublishedChanges", false).append("updatedAt", Date.from(oldTime))
                        .append("lastModifiedBy", "prior-actor")
                        .append("trigger", new Document("type", "FORM").append("form",
                                new Document("active", true).append("slug", "old-form")))
                        .append("tasks", List.of(new Document("taskId", "t1").append("privateLiteral", "private-graph")));
                drafts.insertOne(draft);
                var regs = db.getCollection(CollectionNames.FORM_REGISTRATIONS);
                regs.createIndex(new Document("environment", 1).append("slug", 1),
                        new IndexOptions().name(TestFormDraftSlugMutation.ENV_SLUG_INDEX).unique(true));
                regs.createIndex(new Document("workflowDefinitionId", 1).append("environment", 1),
                        new IndexOptions().name(TestFormDraftSlugMutation.WORKFLOW_ENV_INDEX).unique(true));
                var testReg = new Document("_id", registrationId).append("organizationId", org)
                        .append("workflowDefinitionId", workflow).append("environment", "TEST")
                        .append("slug", "old-form-test").append("active", true).append("sourceDraftVersion", 7)
                        .append("updatedAt", Date.from(oldTime)).append("sessionSigningSecret", "private-signing");
                regs.insertOne(testReg);
                var prodReg = new Document("_id", prodId).append("organizationId", org)
                        .append("workflowDefinitionId", workflow).append("environment", "PROD")
                        .append("slug", "old-form").append("active", true).append("updatedAt", Date.from(oldTime))
                        .append("sessionSigningSecret", "private-prod");
                regs.insertOne(prodReg);
                var versions = db.getCollection(CollectionNames.WORKFLOW_VERSIONS);
                var published = new Document("_id", new ObjectId()).append("organizationId", org)
                        .append("workflowDefinitionId", workflow).append("version", 2)
                        .append("snapshotType", "PUBLISHED").append("trigger",
                                new Document("type", "FORM").append("form", new Document("slug", "old-form")));
                versions.insertOne(published);

                var journal = db.getCollection(AcceptedRootPublication.JOURNAL);
                journal.createIndex(new Document("partitionType", 1).append("partitionScopeId", 1).append("operationEventKey", 1),
                        new IndexOptions().name(AcceptedRootPublication.EVENT_INDEX).unique(true));
                journal.createIndex(new Document("eventId", 1), new IndexOptions().unique(true));
                var delivery = db.getCollection(AcceptedRootPublication.DELIVERY);
                delivery.createIndex(new Document("partitionType", 1).append("partitionScopeId", 1).append("eventId", 1)
                        .append("sinkId", 1), new IndexOptions().name(AcceptedRootPublication.DELIVERY_INDEX).unique(true));
                var schema = db.getCollection(AcceptedRootPublication.SCHEMA);
                schema.insertOne(TestFormDraftSlugMutation.schemaMarker());
                var guards = db.getCollection(ScopedSourceWriteFence.COLLECTION);
                guards.insertMany(List.of(guard("actor:" + actor.toHexString()), guard("org:" + org)));

                assertEquals(TestFormDraftSlugMutation.Decision.UNAVAILABLE, writer.change(command).decision());
                assertEquals(draft, drafts.find(eq("_id", wfId)).first());
                assertEquals(testReg, regs.find(eq("_id", registrationId)).first());
                // Isolated fixture: no application path can create/certify READY.
                schema.insertOne(new Document("_id", TestFormDraftSlugMutation.CUTOVER_MARKER)
                        .append("state", "READY").append("protocol", 1).append("legacySourceWritesDisabled", true)
                        .append("legacyWritersDrained", true).append("allAffectedWritersCoordinated", true));
                assertEquals(TestFormDraftSlugMutation.Decision.UNAVAILABLE, writer.change(command).decision());
                assertEquals(0L, journal.countDocuments());
                guards.updateMany(new Document(), set("state", "READY"));

                String foreignReg = UUID.randomUUID().toString();
                regs.insertOne(new Document("_id", foreignReg).append("organizationId", "foreign")
                        .append("workflowDefinitionId", "foreign-wf").append("environment", "TEST")
                        .append("slug", "new-form-test"));
                assertEquals(TestFormDraftSlugMutation.Decision.CONFLICT, writer.change(command).decision());
                assertEquals(draft, drafts.find(eq("_id", wfId)).first());
                assertEquals(0L, journal.countDocuments());
                regs.deleteOne(eq("_id", foreignReg));

                var result = writer.change(command);
                assertEquals(TestFormDraftSlugMutation.Decision.ACCEPTED, result.decision());
                assertEquals(8, result.sourceDraftVersion());
                assertEquals(now, result.registrationUpdatedAt());
                Document updatedDraft = drafts.find(eq("_id", wfId)).first();
                Document updatedReg = regs.find(eq("_id", registrationId)).first();
                assertEquals("new-form", updatedDraft.get("trigger", Document.class).get("form", Document.class).getString("slug"));
                assertEquals(8, updatedDraft.getInteger("draftVersion"));
                assertEquals(Boolean.TRUE, updatedDraft.getBoolean("hasUnpublishedChanges"));
                assertEquals("PUBLISHED", updatedDraft.getString("status"));
                assertEquals(2, updatedDraft.getInteger("publishedVersion"));
                assertEquals(draft.get("tasks"), updatedDraft.get("tasks"));
                assertEquals("new-form-test", updatedReg.getString("slug"));
                assertEquals(8, updatedReg.getInteger("sourceDraftVersion"));
                assertEquals(Date.from(now), updatedReg.getDate("updatedAt"));
                assertEquals("private-signing", updatedReg.getString("sessionSigningSecret"));
                assertEquals(prodReg, regs.find(eq("_id", prodId)).first());
                assertEquals(published, versions.find().first());
                assertEquals(1L, versions.countDocuments());
                assertEquals(0L, db.getCollection(CollectionNames.TEST_FORM_DRAFT_SNAPSHOTS).countDocuments());

                Document event = journal.find(eq("_id", result.revisionEventId())).first();
                assertEquals("TEST_FORM_DRAFT_SLUG_CHANGED", event.getString("action"));
                assertEquals(7, event.getInteger("previousDraftVersion"));
                assertEquals(8, event.getInteger("sourceDraftVersion"));
                assertEquals("ACCEPTED", event.getString("outcome"));
                assertTrue(event.getString("operationFingerprint").matches("[0-9a-f]{64}"));
                for (String secret : List.of("new-form", "old-form", "private workflow name", "private-graph",
                        "private-signing", hash, operation.toString())) assertFalse(event.toJson().contains(secret));
                assertEquals("PENDING", delivery.find(eq("_id", result.revisionEventId())).first().getString("status"));
                assertEquals(2L, guards.find(eq("_id", "org:" + org)).first().getLong("authorityRevision"));

                var replay = writer.change(command);
                assertEquals(TestFormDraftSlugMutation.Decision.REPLAYED, replay.decision());
                assertEquals(result.revisionEventId(), replay.revisionEventId());
                assertEquals(1L, journal.countDocuments());
                assertEquals(1L, delivery.countDocuments());
                assertEquals(TestFormDraftSlugMutation.Decision.CONFLICT, writer.change(
                        new TestFormDraftSlugMutation.Command(context, workflow, registrationId, 7, oldTime, "other-form", operation)).decision());
                assertEquals(TestFormDraftSlugMutation.Decision.CONFLICT, writer.change(
                        new TestFormDraftSlugMutation.Command(context, workflow, registrationId, 7, oldTime, "other-form", UUID.randomUUID())).decision());

                // Force actual late transaction failure after both source updates and
                // journal insert. The isolated collection validator rejects delivery.
                db.runCommand(new Document("collMod", AcceptedRootPublication.DELIVERY)
                        .append("validator", new Document("sinkId", new Document("$eq", "FIXTURE_REJECT"))));
                var later = new TestFormDraftSlugMutation(client, name, Clock.fixed(now.plusSeconds(1), ZoneOffset.UTC), limits, key);
                var laterCommand = new TestFormDraftSlugMutation.Command(context, workflow, registrationId,
                        8, now, "after-form", UUID.randomUUID());
                assertEquals(TestFormDraftSlugMutation.Decision.UNAVAILABLE, later.change(laterCommand).decision());
                assertEquals(updatedDraft, drafts.find(eq("_id", wfId)).first());
                assertEquals(updatedReg, regs.find(eq("_id", registrationId)).first());
                assertEquals(2L, guards.find(eq("_id", "org:" + org)).first().getLong("authorityRevision"));
                assertEquals(1L, journal.countDocuments());
                assertEquals(1L, delivery.countDocuments());

                sessions.deleteOne(eq("_id", hash));
                assertEquals(TestFormDraftSlugMutation.Decision.DENIED, writer.change(command).decision());
            } finally { db.drop(); }
        }
    }

    private static Document guard(String scope) {
        return new Document("_id", scope).append("state", "PREPARED").append("protocol", 1)
                .append("authorityRevision", 1L).append("serialization", 0L);
    }
}
