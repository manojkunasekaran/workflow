package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import com.mongodb.ConnectionString;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.app.persistence.admission.DormantPublicationControlStore.*;
import static com.app.persistence.admission.DormantPublicationControlStore.Action.*;
import static com.app.persistence.admission.DormantPublicationControlStore.Decision.*;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.*;
import static org.junit.jupiter.api.Assertions.*;

class DormantPublicationControlStoreMongoIT {
    private static final String ORG = "synthetic-org-a";
    private static final String OTHER = "synthetic-org-b";
    private static final String ACTOR = "synthetic-publisher";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-30T12:00:00Z"), ZoneOffset.UTC);
    private static final AdmissionTransactionRunner.Limits LIMITS =
            new AdmissionTransactionRunner.Limits(30, 3, Duration.ofSeconds(30));
    private static final byte[] KEY = new byte[32];
    static { Arrays.fill(KEY, (byte) 66); }

    @Test
    void actualMappedPublicationShadowAtomicReplayAndFencedReconciliation() throws Exception {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        int number = Integer.parseInt(port);
        assertTrue(number > 0 && number <= 65535);
        var uri = new ConnectionString("mongodb://127.0.0.1:" + number
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                + "&connectTimeoutMS=5000&socketTimeoutMS=10000");
        try (var client = MongoClients.create(uri); var clientB = MongoClients.create(uri)) {
            Document hello = client.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            String name = "wap_qa_publication_" + UUID.randomUUID().toString().replace("-", "");
            var db = client.getDatabase(name);
            var template = new MongoTemplate(client, name);
            String workflow = UUID.randomUUID().toString();
            String foreign = UUID.randomUUID().toString();
            try {
                // Source fields use actual Spring entity/snapshot mapping, not invented BSON.
                var source = WorkflowDefinition.builder().id(workflow).organizationId(ORG)
                        .name("Synthetic current source").status(WorkflowStatus.PUBLISHED)
                        .tasks(List.of()).draftVersion(5).publishedVersion(1).hasUnpublishedChanges(true).build();
                template.insert(source);
                var other = WorkflowDefinition.builder().id(foreign).organizationId(OTHER)
                        .name("Synthetic foreign").status(WorkflowStatus.PUBLISHED)
                        .tasks(List.of()).draftVersion(5).publishedVersion(1).build();
                template.insert(other);
                var v1 = snapshot(template, source, 1, WorkflowVersionSnapshotType.PUBLISHED);
                var backup = snapshot(template, source, 2, WorkflowVersionSnapshotType.PRE_RESTORE_BACKUP);
                var v3 = snapshot(template, source, 3, WorkflowVersionSnapshotType.PUBLISHED);
                var v4 = snapshot(template, other, 4, WorkflowVersionSnapshotType.PUBLISHED);
                var definitions = db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS);
                var versions = db.getCollection(CollectionNames.WORKFLOW_VERSIONS);
                var sourceFilter = eq("_id", workflow);
                Document originalDefinition = definitions.find(sourceFilter).first();
                assertEquals(ORG, originalDefinition.get("organizationId"));
                assertEquals("PUBLISHED", originalDefinition.get("status"));
                assertEquals(Integer.valueOf(5), originalDefinition.get("draftVersion"));
                assertEquals(Integer.valueOf(1), originalDefinition.get("publishedVersion"));
                Document originalPin = versions.find(eq("_id", v3.getId())).first();
                assertEquals(ORG, originalPin.get("organizationId"));
                assertEquals(workflow, originalPin.get("workflowDefinitionId"));
                assertEquals(Integer.valueOf(3), originalPin.get("version"));
                assertEquals("PUBLISHED", originalPin.get("snapshotType"));

                String index = MongoManualAdmissionAuthorization.VERSION_INDEX;
                assertTrue(open(client, db).isEmpty());
                versions.createIndex(MongoManualAdmissionAuthorization.versionKeys(), new IndexOptions().name(index));
                assertTrue(open(client, db).isEmpty());
                versions.dropIndex(index);
                versions.createIndex(MongoManualAdmissionAuthorization.versionKeys(),
                        new IndexOptions().name(index).unique(true).partialFilterExpression(eq("snapshotType", "PUBLISHED")));
                assertTrue(open(client, db).isEmpty());
                versions.dropIndex(index);
                versions.createIndex(MongoManualAdmissionAuthorization.versionKeys(), new IndexOptions().name(index).unique(true));
                var a = open(client, db).orElseThrow();
                var b = open(clientB, clientB.getDatabase(name)).orElseThrow();
                a.createSchemaForVerifiedEmptyFixture();
                String controlId = a.controlKey(ORG, workflow);
                String authorityId = a.authorityKey(ORG, workflow, ACTOR);
                Document ready = new Document("_id", controlId).append("schemaVersion", 1)
                        .append("organizationId", ORG).append("workflowId", workflow).append("state", "READY")
                        .append("revision", 1L).append("generation", 0L).append("desiredState", "PUBLISHED")
                        .append("desiredVersion", 1).append("lastPublishedVersion", 1)
                        .append("expectedSourceStatus", "PUBLISHED").append("expectedSourceVersion", 1)
                        .append("expectedSourceDraftVersion", 5).append("approvedVersion", 3)
                        .append("approvedSnapshotId", v3.getId()).append("appliedBindingState", "UNVERIFIED");
                Document authority = new Document("_id", authorityId).append("schemaVersion", 1)
                        .append("organizationId", ORG).append("workflowId", workflow).append("actorRef", ACTOR)
                        .append("state", "ACTIVE").append("canPublish", true).append("revision", 9L).append("fence", 0L);
                var controls = db.getCollection(CONTROLS);
                var grants = db.getCollection(AUTHORITIES);
                var controlFilter = eq("_id", controlId);
                var authorityFilter = eq("_id", authorityId);
                var publish = new Command(ORG, ACTOR, workflow, 9, 1, 0, PUBLISH_APPROVED, 3, "first-opaque-key");
                var publishB = new Command(ORG, ACTOR, workflow, 9, 1, 0, PUBLISH_APPROVED, 3, "second-opaque-key");

                // Missing authority and readiness deny, without exposing current state or mutating anything.
                deny(a.transition(publish), DENIED);
                grants.insertOne(authority);
                deny(a.transition(publish), UNAVAILABLE);
                controls.insertOne(ready);
                deny(a.transition(new Command(OTHER, ACTOR, workflow, 9, 1, 0, PUBLISH_APPROVED, 3, "wrong-org")), DENIED);
                deny(a.transition(new Command(ORG, "other-actor", workflow, 9, 1, 0, PUBLISH_APPROVED, 3, "wrong-actor")), DENIED);
                deny(a.transition(new Command(ORG, ACTOR, workflow, 8, 1, 0, PUBLISH_APPROVED, 3, "stale-grant")), DENIED);
                deny(a.transition(new Command(ORG, ACTOR, workflow, 9, 1, 1, PUBLISH_APPROVED, 3, "bad-generation")), CONFLICT);
                // Invalid, stale or foreign source pointers never become accepted desired publications.
                deny(a.transition(new Command(ORG, ACTOR, workflow, 9, 1, 0, PUBLISH_APPROVED, 1, "old-version")), DENIED);
                deny(a.transition(new Command(ORG, ACTOR, workflow, 9, 1, 0, PUBLISH_APPROVED, 4, "unapproved")), DENIED);
                controls.updateOne(controlFilter, combine(set("approvedVersion", 2), set("approvedSnapshotId", backup.getId())));
                deny(a.transition(new Command(ORG, ACTOR, workflow, 9, 1, 0, PUBLISH_APPROVED, 2, "backup-typed")), DENIED);
                controls.updateOne(controlFilter, combine(set("approvedVersion", 4), set("approvedSnapshotId", v4.getId())));
                deny(a.transition(new Command(ORG, ACTOR, workflow, 9, 1, 0, PUBLISH_APPROVED, 4, "foreign-pin")), DENIED);
                controls.replaceOne(controlFilter, ready);
                for (Object malformed : List.of(1, List.of(1L), Long.MAX_VALUE, -1L)) {
                    controls.updateOne(controlFilter, set("revision", malformed));
                    deny(a.transition(publish), UNAVAILABLE);
                }
                controls.replaceOne(controlFilter, ready);
                grants.updateOne(authorityFilter, set("organizationId", List.of(ORG, OTHER)));
                deny(a.transition(publish), DENIED);
                grants.replaceOne(authorityFilter, authority);
                definitions.updateOne(sourceFilter, set("draftVersion", 6));
                deny(a.transition(publish), DENIED);
                definitions.updateOne(sourceFilter, set("draftVersion", 5));
                definitions.updateOne(sourceFilter, set("publishedVersion", 1L));
                deny(a.transition(publish), DENIED);
                definitions.updateOne(sourceFilter, set("publishedVersion", 1));
                definitions.updateOne(sourceFilter, set("organizationId", List.of(ORG, OTHER)));
                deny(a.transition(publish), DENIED);
                definitions.updateOne(sourceFilter, set("organizationId", ORG));
                versions.updateOne(eq("_id", v3.getId()), set("version", 3L));
                deny(a.transition(publish), DENIED);
                versions.updateOne(eq("_id", v3.getId()), set("version", 3));
                versions.updateOne(eq("_id", v3.getId()), set("snapshotType", "PRE_RESTORE_BACKUP"));
                deny(a.transition(publish), DENIED);
                versions.updateOne(eq("_id", v3.getId()), set("snapshotType", "PUBLISHED"));
                assertEquals(ready, controls.find(controlFilter).first());
                assertEquals(authority, grants.find(authorityFilter).first());
                count(db, 0);
                System.out.println("PASS: missing authority/readiness, malformed/scoped source, unapproved/backup/foreign pin all denied; no staged or actual writes");

                // Two actual Mongo clients race one expected control revision/generation.
                var pool = Executors.newFixedThreadPool(2);
                Outcome first, second;
                try {
                    var readyToRace = new CountDownLatch(2);
                    var start = new CountDownLatch(1);
                    var x = pool.submit(() -> {
                        readyToRace.countDown();
                        assertTrue(start.await(5, TimeUnit.SECONDS));
                        return a.transition(publish);
                    });
                    var y = pool.submit(() -> {
                        readyToRace.countDown();
                        assertTrue(start.await(5, TimeUnit.SECONDS));
                        return b.transition(publishB);
                    });
                    assertTrue(readyToRace.await(5, TimeUnit.SECONDS));
                    start.countDown();
                    first = x.get(30, TimeUnit.SECONDS);
                    second = y.get(30, TimeUnit.SECONDS);
                } finally {
                    pool.shutdownNow();
                    assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
                }
                assertEquals(1, List.of(first, second).stream().filter(o -> o.decision() == ACCEPTED).count());
                assertEquals(1, List.of(first, second).stream().filter(o -> o.decision() == CONFLICT).count());
                Command winner = first.decision() == ACCEPTED ? publish : publishB;
                Outcome accepted = first.decision() == ACCEPTED ? first : second;
                assertEquals(Long.valueOf(2L), accepted.revision());
                assertEquals(Long.valueOf(1L), accepted.generation());
                assertEquals(Desired.PUBLISHED, accepted.desired());
                assertEquals(Integer.valueOf(3), accepted.version());
                assertNotNull(accepted.eventId());
                Document committed = controls.find(controlFilter).first();
                Document granted = grants.find(authorityFilter).first();
                assertEquals(Long.valueOf(2L), committed.get("revision"));
                assertEquals(Long.valueOf(1L), committed.get("generation"));
                assertEquals(Integer.valueOf(3), committed.get("desiredVersion"));
                assertEquals(Integer.valueOf(3), committed.get("lastPublishedVersion"));
                assertNull(committed.get("approvedVersion"));
                assertNull(committed.get("approvedSnapshotId"));
                assertEquals(Long.valueOf(1L), granted.get("fence"));
                count(db, 1);
                Document intent = db.getCollection(RECONCILIATION).find(eq("eventId", accepted.eventId())).first();
                assertEquals("BLOCKED", intent.get("status"));
                assertEquals("APPLIED_BINDING_UNVERIFIED", intent.get("reason"));
                assertEquals(Long.valueOf(0L), intent.get("previousDesiredGeneration"));
                assertEquals(Long.valueOf(1L), intent.get("desiredGeneration"));
                assertEquals(Integer.valueOf(1), intent.get("previousDesiredVersion"));
                assertEquals(Integer.valueOf(3), intent.get("desiredVersion"));
                assertFalse(intent.containsKey("dueAt"));
                assertFalse(intent.containsKey("leaseExpiresAt"));
                Document ledger = db.getCollection(OPERATIONS).find(eq("eventId", accepted.eventId())).first();
                Document event = db.getCollection(JOURNAL).find(eq("_id", accepted.eventId())).first();
                Document delivery = db.getCollection(DELIVERY).find(eq("_id", accepted.eventId())).first();
                assertEquals(ORG, event.get("partitionScopeId"));
                assertEquals(workflow, event.get("resourceId"));
                assertEquals(ACTOR, event.get("actorRef"));
                assertEquals("ACCEPTED", event.get("outcome"));
                assertEquals("PUBLICATION_DESIRED_STAGED", event.get("action"));
                assertEquals("PENDING", delivery.get("status"));
                assertFalse(ledger.toJson().contains(winner.idempotencyKey()));
                assertFalse(event.toJson().contains(winner.idempotencyKey()));
                assertFalse(intent.toJson().contains(winner.idempotencyKey()));
                assertEquals(originalDefinition, definitions.find(sourceFilter).first());
                assertEquals(originalPin, versions.find(eq("_id", v3.getId())).first());
                assertNotNull(versions.find(eq("_id", v1.getId())).first());
                System.out.println("PASS: two actual clients, exact one staged revision/generation/desired pin and blocked intent, immutable actual source untouched");

                // Same-key replay is read-only and re-authorized; no duplicate events or grant touch.
                replay(a.transition(winner), accepted);
                deny(a.transition(new Command(ORG, ACTOR, workflow, 9, 1, 0, UNPUBLISH, null, winner.idempotencyKey())), CONFLICT);
                grants.updateOne(authorityFilter, set("state", "REVOKED"));
                deny(a.transition(winner), DENIED);
                grants.replaceOne(authorityFilter, granted);
                db.getCollection(RECONCILIATION).updateOne(eq("_id", intent.get("_id")), set("desiredGeneration", List.of(1L)));
                deny(a.transition(winner), UNAVAILABLE);
                db.getCollection(RECONCILIATION).replaceOne(eq("_id", intent.get("_id")), intent);
                db.getCollection(RECONCILIATION).updateOne(eq("_id", intent.get("_id")), set("previousDesiredVersion", 2));
                deny(a.transition(winner), UNAVAILABLE);
                db.getCollection(RECONCILIATION).replaceOne(eq("_id", intent.get("_id")), intent);
                db.getCollection(RECONCILIATION).updateOne(eq("_id", intent.get("_id")), set("previousDesiredGeneration", 1L));
                deny(a.transition(winner), UNAVAILABLE);
                db.getCollection(RECONCILIATION).replaceOne(eq("_id", intent.get("_id")), intent);
                db.getCollection(RECONCILIATION).updateOne(eq("_id", intent.get("_id")), set("dueAt", Date.from(CLOCK.instant())));
                deny(a.transition(winner), UNAVAILABLE);
                db.getCollection(RECONCILIATION).replaceOne(eq("_id", intent.get("_id")), intent);
                db.getCollection(JOURNAL).updateOne(eq("_id", event.get("_id")), set("outcome", "DENIED"));
                deny(a.transition(winner), UNAVAILABLE);
                db.getCollection(JOURNAL).replaceOne(eq("_id", event.get("_id")), event);
                db.getCollection(JOURNAL).updateOne(eq("_id", event.get("_id")), set("metadata.previousDesiredVersion", 2));
                deny(a.transition(winner), UNAVAILABLE);
                db.getCollection(JOURNAL).replaceOne(eq("_id", event.get("_id")), event);
                db.getCollection(JOURNAL).updateOne(eq("_id", event.get("_id")), set("actorRef", "wrong-actor"));
                deny(a.transition(winner), UNAVAILABLE);
                db.getCollection(JOURNAL).replaceOne(eq("_id", event.get("_id")), event);
                db.getCollection(OPERATIONS).updateOne(eq("_id", ledger.get("_id")), set("organizationId", List.of(ORG, OTHER)));
                deny(a.transition(winner), DENIED);
                db.getCollection(OPERATIONS).replaceOne(eq("_id", ledger.get("_id")), ledger);
                replay(a.transition(winner), accepted);
                assertEquals(committed, controls.find(controlFilter).first());
                assertEquals(granted, grants.find(authorityFilter).first());
                count(db, 1);

                // Server-side rejection of the *last* evidence write rolls every prior write back.
                var unpublish = new Command(ORG, ACTOR, workflow, 9, 2, 1, UNPUBLISH, null, "unpublish-opaque-key");
                db.runCommand(new Document("collMod", DELIVERY).append("validator",
                        new Document("sinkId", "FAIL_SYNTHETIC_VALIDATOR")));
                deny(a.transition(unpublish), UNAVAILABLE);
                assertEquals(committed, controls.find(controlFilter).first());
                assertEquals(granted, grants.find(authorityFilter).first());
                count(db, 1);
                db.runCommand(new Document("collMod", DELIVERY).append("validator", new Document()));
                Outcome disabled = a.transition(unpublish);
                assertEquals(ACCEPTED, disabled.decision());
                assertEquals(Desired.UNPUBLISHED, disabled.desired());
                assertEquals(Long.valueOf(3L), disabled.revision());
                assertEquals(Long.valueOf(2L), disabled.generation());
                assertNull(disabled.version());
                Document off = controls.find(controlFilter).first();
                assertEquals(Integer.valueOf(3), off.get("lastPublishedVersion"));
                assertNull(off.get("desiredVersion"));
                Document disabledIntent = db.getCollection(RECONCILIATION).find(eq("eventId", disabled.eventId())).first();
                assertEquals(Integer.valueOf(3), disabledIntent.get("previousDesiredVersion"));
                assertEquals("BLOCKED", disabledIntent.get("status"));
                assertNull(disabledIntent.get("desiredVersion"));
                replay(a.transition(winner), accepted); // historical staged result, not new publication
                replay(a.transition(unpublish), disabled);
                deny(a.transition(new Command(ORG, ACTOR, workflow, 9, 3, 2, PUBLISH_APPROVED, 3, "reuse-old-approved")), DENIED);
                count(db, 2);
                assertEquals(originalDefinition, definitions.find(sourceFilter).first());
                assertEquals(originalPin, versions.find(eq("_id", v3.getId())).first());
                assertEquals(4L, versions.countDocuments());
                System.out.println("PASS: replay reauth and complete exact evidence, actual last-write validator rollback, blocked unpublish intent, monotone version high-water and unchanged source");

                versions.dropIndex(index);
                assertTrue(open(client, db).isEmpty());
                deny(a.transition(winner), UNAVAILABLE); // existing adapter's exact hint fails closed for published replay
                count(db, 2);
                System.out.println("PASS: dropped or wrong authoritative immutable index denies readiness/replay, no trigger/provider calls");
            } finally {
                db.drop();
            }
        }
    }

    private static WorkflowVersion snapshot(MongoTemplate template, WorkflowDefinition source, int version,
                                            WorkflowVersionSnapshotType type) {
        var snapshot = new WorkflowVersionSnapshotMapper().toSnapshot(source, version, type, ACTOR, null, null, null);
        snapshot.setId(UUID.randomUUID().toString());
        return template.insert(snapshot);
    }

    private static java.util.Optional<DormantPublicationControlStore> open(MongoClient client, MongoDatabase db) {
        return DormantPublicationControlStore.openVerified(client, db.getName(), CLOCK, LIMITS, KEY, Duration.ofSeconds(5));
    }

    private static void deny(Outcome actual, Decision expected) {
        assertEquals(expected, actual.decision());
        assertNull(actual.revision());
        assertNull(actual.generation());
        assertNull(actual.desired());
        assertNull(actual.version());
        assertNull(actual.eventId());
    }

    private static void replay(Outcome actual, Outcome accepted) {
        assertEquals(REPLAYED, actual.decision());
        assertEquals(accepted.revision(), actual.revision());
        assertEquals(accepted.generation(), actual.generation());
        assertEquals(accepted.desired(), actual.desired());
        assertEquals(accepted.version(), actual.version());
        assertEquals(accepted.eventId(), actual.eventId());
    }

    private static void count(MongoDatabase db, long expected) {
        for (String name : List.of(OPERATIONS, RECONCILIATION, JOURNAL, DELIVERY))
            assertEquals(expected, db.getCollection(name).countDocuments());
    }
}
