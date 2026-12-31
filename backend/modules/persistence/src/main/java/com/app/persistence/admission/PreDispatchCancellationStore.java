package com.app.persistence.admission;

import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import org.bson.BsonType;
import org.bson.Document;
import org.bson.conversions.Bson;
import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.Objects;
import java.util.UUID;
import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.app.persistence.admission.WorkerLeaseStore.*;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.*;

/** QA-only cancellation of a manual admitted root before any publisher ownership.
 * No cancellation after any attempt, no release/refund/retry, no production status or route.
 * Uses actual mapped source authorization, subject to coordinated source-writer gate.
 */
final class PreDispatchCancellationStore {
    static final String CANCELLED = "FIXTURE_CANCELLED_BEFORE_DISPATCH";
    enum Decision { CANCELLED, REPLAYED, DENIED, UNAVAILABLE }

    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final MongoManualAdmissionAuthorization authorization;

    PreDispatchCancellationStore(MongoClient client, String database, Clock clock,
                                 AdmissionTransactionRunner.Limits limits,
                                 MongoManualAdmissionAuthorization authorization) {
        db = client.getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        runner = new AdmissionTransactionRunner(client, clock, limits);
        this.authorization = Objects.requireNonNull(authorization);
    }

    Decision cancel(Command command, String rootId) {
        Objects.requireNonNull(command);
        if (rootId == null || !rootId.matches("[A-Za-z0-9_-]{1,128}")) return Decision.DENIED;
        var result = runner.run((session, now) -> cancelInTransaction(session, now, command, rootId));
        if (result instanceof AdmissionTransactionRunner.Committed<Decision> committed) return committed.value();
        return Decision.UNAVAILABLE;
    }

    private Decision cancelInTransaction(ClientSession session, Instant now, Command command, String rootId) {
        String org = command.organizationId();
        String actor = command.actorRef();
        Bson rootIdentity = and(eq("_id", rootId), exact("organizationId", org),
                exact("workflowId", command.workflowId()), exact("createdBy", actor),
                exact("pool", "PRODUCTION"), exact("triggeredBy", "MANUAL"), exact("executionType", "ASYNC"),
                scalar("admissionId", BsonType.STRING), scalar("workflowDefinitionId", BsonType.STRING),
                scalar("workflowVersion", BsonType.INT32), gt("workflowVersion", 0),
                scalar("wakeGeneration", BsonType.INT64), eq("wakeGeneration", 0L),
                scalar("workerFence", BsonType.INT64), eq("workerFence", 0L),
                exists("workerOwner", false), exists("workerLeaseUntil", false),
                exists("concurrencySlotHeld", false), exists("concurrencySlotEpoch", false),
                exists("fixtureTerminalPlan", false), exists("taskOccurrenceCursor", false),
                exists("pendingTaskOccurrenceId", false), exists("pendingTaskFixtureOperation", false));
        Document root = db.getCollection(ROOTS).find(session, rootIdentity).first();
        if (root == null) return Decision.DENIED;
        String admissionId = root.getString("admissionId");
        String definitionId = root.getString("workflowDefinitionId");
        int version = root.getInteger("workflowVersion");
        if (!admissionId.matches("[0-9a-f]{64}") || !command.workflowId().equals(definitionId)
                || (command.requestedVersion() != null && command.requestedVersion() != version))
            return Decision.DENIED;
        if (!authorization.canReadExisting(session, command, rootId, new Pin(definitionId, version))
                || db.getCollection(ADMISSIONS).find(session, and(eq("_id", admissionId),
                    exact("organizationId", org), exact("actorRef", actor), exact("rootExecutionId", rootId),
                    exact("workflowId", command.workflowId()), exact("workflowDefinitionId", definitionId),
                    scalar("workflowVersion", BsonType.INT32), eq("workflowVersion", version),
                    exact("originNamespace", "MANUAL_V1"), exact("pool", "PRODUCTION"))).first() == null
                || db.getCollection(CONCURRENCY_SLOTS).find(session, eq("_id", rootId)).first() != null
                || db.getCollection("execution_task_occurrences").find(session,
                    eq("rootExecutionId", rootId)).limit(1).first() != null)
            return Decision.DENIED;

        Bson untouchedDispatch = and(eq("_id", rootId + ":0"), exact("organizationId", org),
                exact("executionId", rootId), scalar("schemaVersion", BsonType.INT32), eq("schemaVersion", 1),
                scalar("wakeGeneration", BsonType.INT64), eq("wakeGeneration", 0L),
                scalar("attempts", BsonType.INT64), eq("attempts", 0L),
                scalar("publisherFence", BsonType.INT64), eq("publisherFence", 0L),
                scalar("dueAt", BsonType.DATE_TIME), exists("publisherOwner", false), exists("leaseUntil", false),
                exists("lastReason", false), exists("sentAt", false), exists("quarantinedAt", false));
        if (CANCELLED.equals(root.get("status"))) {
            Object event = root.get("fixtureCancellationEventId");
            if (!(event instanceof String id) || !actor.equals(root.get("fixtureCancelledBy"))
                    || !(root.get("fixtureCancelledAt") instanceof Date time)) return Decision.DENIED;
            if (db.getCollection(OUTBOX).find(session, and(untouchedDispatch, exact("status", CANCELLED),
                        exact("fixtureCancellationEventId", id), eq("fixtureCancelledAt", time))).first() == null
                    || db.getCollection(JOURNAL).find(session, and(eq("_id",id), exact("organizationId",org),
                        exact("actorRef",actor), exact("resourceId",rootId), exact("action",CANCELLED))).first() == null
                    || db.getCollection(DELIVERY).find(session, and(eq("_id",id), exact("partitionScopeId",org),
                        exact("eventId",id))).first() == null) return Decision.DENIED;
            return Decision.REPLAYED;
        }
        if (!"QUEUED".equals(root.get("status")) || root.containsKey("fixtureCancellationEventId")
                || root.containsKey("fixtureCancelledBy") || root.containsKey("fixtureCancelledAt")) return Decision.DENIED;
        Bson outboxFilter = and(untouchedDispatch, exact("status","PENDING"),
                exists("fixtureCancellationEventId", false), exists("fixtureCancelledAt", false));
        if (db.getCollection(OUTBOX).find(session, outboxFilter).first() == null) return Decision.DENIED;
        Document guard = db.getCollection(GUARDS).find(session, readyConcurrencyGuard(org)).first();
        if (guard == null) return Decision.DENIED;
        // Serialize with guard writers, claims and outbox publisher CAS. Source account/membership
        // writers must be coordinated with this guard before deployment; this is a fixture only.
        Bson sequence = guard.containsKey("fixtureCancelSequence")
                ? and(scalar("fixtureCancelSequence", BsonType.INT64), gte("fixtureCancelSequence", 0L),
                  lt("fixtureCancelSequence", Long.MAX_VALUE), eq("fixtureCancelSequence", guard.get("fixtureCancelSequence")))
                : exists("fixtureCancelSequence", false);
        if (guard.containsKey("fixtureCancelSequence") &&
                (!(guard.get("fixtureCancelSequence") instanceof Long n) || n < 0 || n == Long.MAX_VALUE))
            return Decision.DENIED;
        if (db.getCollection(GUARDS).updateOne(session, and(readyConcurrencyGuard(org),
                eq("revision",guard.getLong("revision")), sequence), inc("fixtureCancelSequence",1L))
                .getModifiedCount() != 1) throw new IllegalStateException("Cancellation guard changed");
        String event = UUID.randomUUID().toString();
        Date time = Date.from(now);
        if (db.getCollection(OUTBOX).updateOne(session,outboxFilter,
                combine(set("status",CANCELLED),set("fixtureCancellationEventId",event),set("fixtureCancelledAt",time)))
                .getModifiedCount() != 1) throw new IllegalStateException("Dispatch changed");
        if (db.getCollection(ROOTS).updateOne(session,and(rootIdentity, exact("status","QUEUED")),
                combine(set("status",CANCELLED),set("fixtureCancellationEventId",event),
                        set("fixtureCancelledBy",actor),set("fixtureCancelledAt",time),set("updatedAt",time)))
                .getModifiedCount() != 1) throw new IllegalStateException("Cancellation root changed");
        db.getCollection(JOURNAL).insertOne(session,new Document("_id",event).append("eventId",event)
                .append("schemaVersion",1).append("partitionType","VERIFIED_ORG").append("partitionScopeId",org)
                .append("organizationId",org).append("operationEventKey","fixture-cancel:" + rootId)
                .append("operationId",rootId).append("correlationId",rootId).append("domain","EXECUTION")
                .append("action",CANCELLED).append("source","MANUAL").append("producer","admission-fixture")
                .append("actorKind","USER").append("actorRef",actor).append("resourceType","WORKFLOW_EXECUTION")
                .append("resourceId",rootId).append("workflowId",command.workflowId()).append("workflowVersion",version)
                .append("rootRunId",rootId).append("wakeGeneration",0L).append("outcome","ACCEPTED")
                .append("policyVersion",guard.getLong("revision")).append("occurredAt",time).append("recordedAt",time));
        db.getCollection(DELIVERY).insertOne(session,new Document("_id",event).append("schemaVersion",1)
                .append("partitionType","VERIFIED_ORG").append("partitionScopeId",org).append("eventId",event)
                .append("sinkId","CANONICAL_PROJECTION").append("status","PENDING")
                .append("dueAt",time).append("attempts",0L).append("publisherFence",0L));
        return Decision.CANCELLED;
    }

    private static Bson exact(String key, String value) {
        return and(scalar(key, BsonType.STRING), eq(key,value));
    }
}
