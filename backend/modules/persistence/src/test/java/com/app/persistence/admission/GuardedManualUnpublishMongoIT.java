package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.mongodb.ConnectionString;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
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

import static com.app.persistence.admission.GuardedManualUnpublishWriter.*;
import static com.app.persistence.admission.GuardedManualUnpublishWriter.Status.*;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

class GuardedManualUnpublishMongoIT {
    @Test
    void exactManualUnpublishPreservesNumericHistoryAndAtomicallyAuditsWithNoRegistrationSideEffect() {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        assertTrue(Integer.parseInt(port) > 0 && Integer.parseInt(port) <= 65535);
        var uri = new ConnectionString("mongodb://127.0.0.1:" + port
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&readConcernLevel=majority&serverSelectionTimeoutMS=5000&connectTimeoutMS=5000&socketTimeoutMS=10000");
        try (var client = MongoClients.create(uri)) {
            var hello = client.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            String name = "wap_qa_manual_unpublish_" + UUID.randomUUID().toString().replace("-", "");
            var db = client.getDatabase(name);
            Instant now = Instant.parse("2027-01-01T12:00:00Z"), old = now.minusSeconds(10);
            ObjectId actor = new ObjectId(), tenant = new ObjectId(), definitionId = new ObjectId();
            String org = tenant.toHexString(), workflow = definitionId.toHexString(), hash = "c".repeat(64);
            var writer = new GuardedManualUnpublishWriter(client, name, Clock.fixed(now, ZoneOffset.UTC),
                    new AdmissionTransactionRunner.Limits(2, 2, Duration.ofSeconds(15)), new byte[32]);
            try {
                for (String collection : List.of(CollectionNames.AUTH_SESSIONS, CollectionNames.USER_ACCOUNTS,
                        CollectionNames.ORGANIZATIONS, CollectionNames.ORGANIZATION_MEMBERSHIPS,
                        CollectionNames.WORKFLOW_DEFINITIONS, CollectionNames.WORKFLOW_VERSIONS,
                        CollectionNames.TRIGGER_REGISTRATIONS, CollectionNames.FORM_REGISTRATIONS,
                        CollectionNames.WORKFLOW_AUDIT_LOGS, ScopedSourceWriteFence.COLLECTION,
                        AcceptedRootPublication.SCHEMA, AcceptedRootPublication.JOURNAL, AcceptedRootPublication.DELIVERY))
                    db.createCollection(collection);
                db.getCollection(CollectionNames.AUTH_SESSIONS).insertOne(new Document("_id", hash)
                        .append("userId", actor).append("activeOrganizationId", org)
                        .append("authenticationProtocol", "OIDC_ID_TOKEN_V1")
                        .append("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001")
                        .append("expiresAt", Date.from(now.plusSeconds(120))));
                db.getCollection(CollectionNames.USER_ACCOUNTS).insertOne(new Document("_id", actor)
                        .append("signInMethod", "OAUTH").append("platformAdmin", false)
                        .append("authenticationProtocol", "OIDC_ID_TOKEN_V1")
                        .append("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001")
                        .append("email", "private@example.test"));
                db.getCollection(CollectionNames.ORGANIZATIONS).insertOne(new Document("_id", tenant));
                db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).insertOne(new Document("_id", new ObjectId())
                        .append("userId", actor).append("organizationId", org).append("role", "ORGANIZATION_ADMIN"));

                var definitions = db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS);
                var versions = db.getCollection(CollectionNames.WORKFLOW_VERSIONS);
                var journal = db.getCollection(AcceptedRootPublication.JOURNAL);
                var delivery = db.getCollection(AcceptedRootPublication.DELIVERY);
                var view = db.getCollection(CollectionNames.WORKFLOW_AUDIT_LOGS);
                var guards = db.getCollection(ScopedSourceWriteFence.COLLECTION);
                var original = new Document("_id", definitionId).append("organizationId", org)
                        .append("status", "PUBLISHED").append("draftVersion", 8).append("publishedVersion", 3)
                        .append("hasUnpublishedChanges", true).append("updatedAt", Date.from(old))
                        .append("name", "PRIVATE_NAME").append("trigger", new Document("type", "MANUAL"))
                        .append("tasks", List.of(new Document("taskId", "example").append("config", "PRIVATE_GRAPH")));
                definitions.insertOne(original);
                var priorVersions = List.of(version(workflow, org, 1, "PUBLISHED"),
                        version(workflow, org, 2, "PRE_RESTORE_BACKUP"), version(workflow, org, 3, "PUBLISHED"));
                versions.insertMany(priorVersions);
                assertEquals(UNAVAILABLE, writer.unpublish(actor, org, hash, workflow, 8, 3, old).status());
                indexes(db);

                // Exact externally prepared fixture only; writer does not install markers or READY guards.
                var schema = db.getCollection(AcceptedRootPublication.SCHEMA);
                schema.insertOne(GuardedManualUnpublishWriter.schemaMarker());
                guards.insertMany(List.of(guard("actor:" + actor.toHexString()), guard("org:" + org)));
                assertEquals(UNAVAILABLE, writer.unpublish(actor, org, hash, workflow, 8, 3, old).status());
                schema.insertOne(new Document("_id", CUTOVER_MARKER).append("state", "READY").append("protocol", 1)
                        .append("legacySourceWritesDisabled", true).append("legacyWritersDrained", true)
                        .append("allAffectedWritersCoordinated", true).append("registrationWritersCoordinated", true)
                        .append("externalAndSchedulerWritersDrained", true));
                assertEquals(UNAVAILABLE, writer.unpublish(actor, org, hash, workflow, 8, 3, old).status());
                guards.updateMany(new Document(), set("state", "READY"));

                var activeAccount = db.getCollection(CollectionNames.USER_ACCOUNTS);
                var activeSession = db.getCollection(CollectionNames.AUTH_SESSIONS);
                activeSession.updateOne(eq("_id", hash), com.mongodb.client.model.Updates.unset("authenticationProtocol"));
                assertEquals(DENIED, writer.unpublish(actor, org, hash, workflow, 8, 3, old).status());
                activeSession.updateOne(eq("_id", hash), set("authenticationProtocol", "OIDC_ID_TOKEN_V1"));
                activeAccount.updateOne(eq("_id", actor), set("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000002"));
                assertEquals(DENIED, writer.unpublish(actor, org, hash, workflow, 8, 3, old).status());
                activeAccount.updateOne(eq("_id", actor), set("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001"));
                assertEquals(DENIED, writer.unpublish(actor, "tenant-b", hash, workflow, 8, 3, old).status());
                assertEquals(CONFLICT, writer.unpublish(actor, org, hash, workflow, 7, 3, old).status());
                assertEquals(CONFLICT, writer.unpublish(actor, org, hash, workflow, 8, 2, old).status());
                assertEquals(CONFLICT, writer.unpublish(actor, org, hash, workflow, 8, 3, old.minusMillis(1)).status());
                definitions.insertOne(new Document("_id", workflow).append("organizationId", org));
                assertEquals(DENIED, writer.unpublish(actor, org, hash, workflow, 8, 3, old).status());
                definitions.deleteOne(eq("_id", workflow));
                definitions.updateOne(eq("_id", definitionId), set("trigger.type", "WEBHOOK"));
                assertEquals(UNSUPPORTED, writer.unpublish(actor, org, hash, workflow, 8, 3, old).status());
                definitions.updateOne(eq("_id", definitionId), set("trigger.type", "MANUAL"));

                var triggers = db.getCollection(CollectionNames.TRIGGER_REGISTRATIONS);
                var forms = db.getCollection(CollectionNames.FORM_REGISTRATIONS);
                triggers.insertOne(new Document("_id", "historical-trigger").append("workflowDefinitionId", workflow)
                        .append("status", "INACTIVE"));
                assertEquals(UNSUPPORTED, writer.unpublish(actor, org, hash, workflow, 8, 3, old).status());
                triggers.deleteOne(eq("_id", "historical-trigger"));
                forms.insertOne(new Document("_id", "historical-form").append("workflowDefinitionId", workflow)
                        .append("environment", "TEST").append("active", false));
                assertEquals(UNSUPPORTED, writer.unpublish(actor, org, hash, workflow, 8, 3, old).status());
                forms.deleteOne(eq("_id", "historical-form"));
                assertEquals(original, definitions.find(eq("_id", definitionId)).first());
                assertEquals(0L, journal.countDocuments());
                assertEquals(0L, view.countDocuments());
                assertEquals(0L, delivery.countDocuments());

                // Late actual Mongo validation error must roll back source, legacy view,
                // canonical journal, and both source guard increments.
                db.runCommand(new Document("collMod", AcceptedRootPublication.DELIVERY)
                        .append("validator", new Document("sinkId", "FIXTURE_REJECT")));
                assertEquals(UNAVAILABLE, writer.unpublish(actor, org, hash, workflow, 8, 3, old).status());
                assertEquals(original, definitions.find(eq("_id", definitionId)).first());
                assertEquals(0L, journal.countDocuments());
                assertEquals(0L, view.countDocuments());
                assertEquals(0L, delivery.countDocuments());
                assertEquals(1L, guards.find(eq("_id", "actor:" + actor.toHexString())).first().getLong("authorityRevision"));
                assertEquals(1L, guards.find(eq("_id", "org:" + org)).first().getLong("authorityRevision"));
                db.runCommand(new Document("collMod", AcceptedRootPublication.DELIVERY).append("validator", new Document()));

                var accepted = writer.unpublish(actor, org, hash, workflow, 8, 3, old);
                assertEquals(ACCEPTED, accepted.status());
                assertEquals(Integer.valueOf(8), accepted.draftVersion());
                assertEquals(Integer.valueOf(3), accepted.previousPublishedVersion());
                assertEquals(now, accepted.committedUpdatedAt());
                var changed = definitions.find(eq("_id", definitionId)).first();
                assertNotNull(changed);
                assertEquals("DRAFT", changed.getString("status"));
                assertFalse(changed.containsKey("publishedVersion"));
                assertEquals(Integer.valueOf(8), changed.getInteger("draftVersion"));
                assertEquals(Boolean.TRUE, changed.getBoolean("hasUnpublishedChanges"));
                assertEquals(Date.from(now), changed.getDate("updatedAt"));
                assertEquals(actor.toHexString(), changed.getString("lastModifiedBy"));
                assertEquals(original.get("tasks"), changed.get("tasks"));
                assertEquals(original.get("trigger"), changed.get("trigger"));
                assertEquals(original.get("name"), changed.get("name"));
                assertEquals(3L, versions.countDocuments());
                for (Document former : priorVersions) assertEquals(former, versions.find(eq("_id", former.get("_id"))).first());
                var event = journal.find(eq("_id", accepted.eventId())).first();
                var row = view.find(eq("_id", accepted.eventId())).first();
                var outbox = delivery.find(eq("_id", accepted.eventId())).first();
                assertNotNull(event); assertNotNull(row); assertNotNull(outbox);
                assertEquals("WORKFLOW_UNPUBLISHED", event.getString("action"));
                assertEquals("UNPUBLISHED", row.getString("action"));
                assertEquals(Integer.valueOf(3), event.getInteger("previousPublishedVersion"));
                assertEquals(Integer.valueOf(8), row.getInteger("version"));
                assertEquals("PENDING", outbox.getString("status"));
                for (String forbidden : List.of("PRIVATE_NAME", "PRIVATE_GRAPH", "private@example.test", hash)) {
                    assertFalse(event.toJson().contains(forbidden));
                    assertFalse(row.toJson().contains(forbidden));
                }
                assertEquals(2L, guards.find(eq("_id", "actor:" + actor.toHexString())).first().getLong("authorityRevision"));
                assertEquals(2L, guards.find(eq("_id", "org:" + org)).first().getLong("authorityRevision"));
                assertEquals(CONFLICT, writer.unpublish(actor, org, hash, workflow, 8, 3, old).status());
                assertEquals(1L, journal.countDocuments());
                assertEquals(1L, view.countDocuments());
                assertEquals(1L, delivery.countDocuments());
                assertEquals(0L, triggers.countDocuments());
                assertEquals(0L, forms.countDocuments());
            } finally { db.drop(); }
        }
    }

    private static Document guard(String scope) {
        return new Document("_id", scope).append("state", "PREPARED").append("protocol", 1)
                .append("authorityRevision", 1L).append("serialization", 0L);
    }
    private static Document version(String workflow, String org, int version, String type) {
        return new Document("_id", UUID.randomUUID().toString()).append("workflowDefinitionId", workflow)
                .append("organizationId", org).append("version", version).append("snapshotType", type)
                .append("trigger", new Document("type", "MANUAL")).append("tasks", List.of(new Document("secret", "PRIVATE_GRAPH")));
    }
    private static void indexes(MongoDatabase db) {
        index(db, CollectionNames.ORGANIZATION_MEMBERSHIPS, SourceAuthorityPreparation.MEMBER_INDEX,
                new Document("userId", 1).append("organizationId", 1), true);
        index(db, CollectionNames.WORKFLOW_VERSIONS, VERSION_INDEX,
                new Document("organizationId", 1).append("workflowDefinitionId", 1).append("version", 1), true);
        index(db, CollectionNames.TRIGGER_REGISTRATIONS, TRIGGER_LOOKUP, new Document("workflowDefinitionId", 1), false);
        index(db, CollectionNames.FORM_REGISTRATIONS, FORM_LOOKUP, new Document("workflowDefinitionId", 1).append("environment", 1), true);
        index(db, CollectionNames.WORKFLOW_AUDIT_LOGS, "org_workflow_timestamp_idx",
                new Document("organizationId", 1).append("workflowDefinitionId", 1).append("timestamp", -1), false);
        index(db, CollectionNames.WORKFLOW_AUDIT_LOGS, "org_timestamp_idx",
                new Document("organizationId", 1).append("timestamp", -1), false);
        index(db, AcceptedRootPublication.JOURNAL, AcceptedRootPublication.EVENT_INDEX,
                new Document("partitionType", 1).append("partitionScopeId", 1).append("operationEventKey", 1), true);
        index(db, AcceptedRootPublication.JOURNAL, "eventId_1", new Document("eventId", 1), true);
        index(db, AcceptedRootPublication.DELIVERY, AcceptedRootPublication.DELIVERY_INDEX,
                new Document("partitionType", 1).append("partitionScopeId", 1).append("eventId", 1).append("sinkId", 1), true);
    }
    private static void index(MongoDatabase db, String collection, String name, Document keys, boolean unique) {
        db.getCollection(collection).createIndex(keys, new IndexOptions().name(name).unique(unique));
    }
}
