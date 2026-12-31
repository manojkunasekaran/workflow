package com.app.persistence.admission;

import com.app.crypto.payload.ClassifiedPayloadLifecycle;
import com.app.crypto.payload.ClassifiedPayloadLifecycle.*;
import com.app.crypto.payload.ClassifiedPayloadProtection.Envelope;
import com.app.crypto.payload.NativeHashResult.Identity;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.bson.types.Binary;

import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.Objects;
import java.util.UUID;

import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.app.persistence.admission.TaskOccurrenceStore.OCCURRENCES;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.*;

/** QA-only single exact native ciphertext retention purge; no live scheduler or broad deletion. */
final class NativeClassifiedPurgeStore {
    enum Result { PURGED, REPLAYED, DENIED, UNAVAILABLE }
    static final String PURGED_STATE = "NATIVE_CIPHERTEXT_PURGED";
    @FunctionalInterface interface Authorization {
        Grant resolve(ClientSession session, String actor, Identity identity);
    }

    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final AdmissionHmac hmac;
    private final RetentionLimits retention;
    private final Authorization authorization;

    NativeClassifiedPurgeStore(MongoClient client, String database, Clock clock,
                               AdmissionTransactionRunner.Limits limits, byte[] stableKey,
                               RetentionLimits retention, Authorization authorization) {
        db = Objects.requireNonNull(client).getDatabase(database);
        runner = new AdmissionTransactionRunner(client, clock, limits);
        hmac = new AdmissionHmac(stableKey);
        this.retention = Objects.requireNonNull(retention);
        this.authorization = Objects.requireNonNull(authorization);
    }

    Result purge(String actor, Identity id, UUID operation) {
        if (actor == null || !actor.matches("[A-Za-z0-9_-]{1,128}") || id == null
                || id.ordinal() != 0 || operation == null) return Result.DENIED;
        try {
            String event = hmac.digest("native-payload-purge-v1", actor, id.organizationId(),
                    id.context().resourceId(), operation.toString());
            var result = runner.run((session, now) -> execute(session, actor, id, event, now));
            if (result instanceof AdmissionTransactionRunner.Committed<Result> committed) return committed.value();
        } catch (RuntimeException ignored) {
            // Unknown/failed commit never implies successful removal. Reconcile exact scoped operation.
        }
        return Result.UNAVAILABLE;
    }

    private Result execute(ClientSession session, String actor, Identity id, String event, Instant now) {
        String org = id.organizationId(), attempt = id.rootExecutionId() + ":0";
        var occurrences = db.getCollection(OCCURRENCES);
        var guards = db.getCollection(GUARDS);
        Document row = occurrences.find(session, and(eq("_id", attempt), eq("organizationId", org))).first();
        Document root = db.getCollection(ROOTS).find(session, and(eq("_id", id.rootExecutionId()), eq("organizationId", org))).first();
        Document guard = guards.find(session, eq("_id", org)).first();
        if (row == null || root == null || guard == null || !org.equals(guard.get("_id"))
                || !"ACTIVE".equals(guard.get("state")) || !(guard.get("classifiedAccessRevision") instanceof Long revision)
                || revision < 1 || !(guard.get("classifiedAccessSequence") instanceof Long serial)
                || serial < 0 || serial == Long.MAX_VALUE || !(row.get("nativePayloadRevision") instanceof Long payloadRevision)
                || payloadRevision < 1 || payloadRevision == Long.MAX_VALUE
                || !(row.get("nativeAccessSequence") instanceof Long rowSequence) || rowSequence < 0 || rowSequence == Long.MAX_VALUE
                || !(row.get("nativeLegalHold") instanceof Boolean hold)
                || !matches(row, id) || !org.equals(root.get("organizationId")) || !id.rootExecutionId().equals(root.get("_id"))
                || !id.definitionId().equals(root.get("workflowDefinitionId")) || !Integer.valueOf(id.version()).equals(root.get("workflowVersion"))
                || !"RUNNING".equals(root.get("status")) || !Long.valueOf(1).equals(root.get("taskOccurrenceCursor"))
                || root.containsKey("taskOccurrenceBlocked") || !(root.get(NativeClassifiedResultStore.PLAN) instanceof Document plan)
                || !matches(plan, id) || !(root.get("admissionId") instanceof String admissionId)
                || !admissionId.equals(row.get("admissionId")) || !admissionId.equals(plan.get("admissionId"))
                || !Objects.equals(plan.get("workflowId"), row.get("workflowId"))
                || !"NATIVE_HASH_CIPHERTEXT_PROOF_V1".equals(row.get("nativeEvidenceKind"))
                || !(row.get("resolvedAt") instanceof Date created) || !(row.get("nativeCiphertextExpiresAt") instanceof Date expires))
            return Result.DENIED;
        Grant grant = authorization.resolve(session, actor, id);
        if (grant == null || grant.revoked() || !now.isBefore(grant.validUntil()) || !actor.equals(grant.actorId())
                || !id.context().equals(grant.context()) || grant.operation() != Operation.PURGE
                || grant.authorityRevision() != revision) return Result.DENIED;

        if (PURGED_STATE.equals(row.get("state"))) {
            // Reconciliation only. A different operation may not take ownership of the tombstone.
            Document recorded = db.getCollection(JOURNAL).find(session, eq("_id", event)).first();
            Document delivery = db.getCollection(DELIVERY).find(session, eq("_id", event)).first();
            if (!row.containsKey("nativeCiphertext") && event.equals(row.get("nativePurgeOperation"))
                    && row.get("nativePurgedAt") instanceof Date && recorded != null && delivery != null
                    && event.equals(recorded.get("eventId")) && org.equals(recorded.get("organizationId"))
                    && actor.equals(recorded.get("actorRef")) && attempt.equals(recorded.get("resourceId"))
                    && "CLASSIFIED_PAYLOAD_PURGED".equals(recorded.get("action")) && "COMPLETED".equals(recorded.get("outcome"))
                    && event.equals(delivery.get("eventId")) && org.equals(delivery.get("partitionScopeId")))
                return Result.REPLAYED;
            return Result.DENIED;
        }
        if (!NativeClassifiedResultStore.STAGED.equals(row.get("state")) || row.containsKey("nativePurgeOperation")
                || row.containsKey("nativePurgedAt") || !(row.get("nativeCiphertext") instanceof Document enc)
                || !Integer.valueOf(1).equals(enc.get("formatVersion"))
                || !"WORKFLOW_RECOVERY".equals(enc.get("purpose")) || !"CLASSIFIED_WORKFLOW_DATA".equals(enc.get("classification"))
                || !id.context().payloadId().equals(enc.get("payloadId")) || !(enc.get("keyVersion") instanceof String version)
                || !(enc.get("wrappedDataKey") instanceof Binary wrapped) || !(enc.get("nonce") instanceof Binary nonce)
                || !(enc.get("ciphertext") instanceof Binary ciphertext) || ciphertext.getData().length != 80)
            return Result.DENIED;
        // Bounds/shape only; no key lookup, unwrap or provider dependency needed for purge.
        new Envelope(1, version, wrapped.getData(), nonce.getData(), ciphertext.getData());
        var intent = new Intent(actor, id.context(), Operation.PURGE, revision, payloadRevision, 0);
        var metadata = new PayloadMetadata(id.context(), version, created.toInstant(), expires.toInstant(),
                PayloadState.STORED, hold, payloadRevision);
        if (ClassifiedPayloadLifecycle.evaluate(intent, grant, metadata, null, retention, now)
                != ClassifiedPayloadLifecycle.Decision.ELIGIBLE_FOR_FENCED_OPERATION)
            return Result.DENIED;
        if (db.getCollection(JOURNAL).find(session, eq("_id", event)).first() != null) return Result.DENIED;
        // Every future grant/hold/lifecycle writer must touch these same exact documents.
        if (guards.updateOne(session, and(eq("_id", org), eq("state", "ACTIVE"),
                        eq("classifiedAccessRevision", revision), eq("classifiedAccessSequence", serial)),
                inc("classifiedAccessSequence", 1L)).getModifiedCount() != 1)
            throw new IllegalStateException("Classified purge authority changed");
        Date time = Date.from(now);
        if (occurrences.updateOne(session, and(eq("_id", attempt), eq("organizationId", org),
                        eq("state", NativeClassifiedResultStore.STAGED), eq("nativePayloadRevision", payloadRevision),
                        eq("nativeAccessSequence", rowSequence), eq("nativeLegalHold", false),
                        eq("nativeCiphertextExpiresAt", expires), eq("nativeCiphertext", enc)),
                combine(unset("nativeCiphertext"), set("state", PURGED_STATE), set("nativePurgedAt", time),
                        set("nativePurgeOperation", event), inc("nativePayloadRevision", 1L),
                        inc("nativeAccessSequence", 1L))).getModifiedCount() != 1)
            throw new IllegalStateException("Classified purge payload changed");
        db.getCollection(JOURNAL).insertOne(session, new Document("_id", event).append("eventId", event)
                .append("schemaVersion", 1).append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("organizationId", org).append("operationEventKey", "native-purge:" + event)
                .append("operationId", event).append("correlationId", event).append("domain", "SECURITY")
                .append("action", "CLASSIFIED_PAYLOAD_PURGED").append("source", "RETENTION")
                .append("producer", "native-classified-retention").append("actorKind", "SERVICE").append("actorRef", actor)
                .append("resourceType", "TASK_OCCURRENCE").append("resourceId", attempt)
                .append("rootRunId", id.rootExecutionId()).append("workflowVersion", id.version())
                .append("taskRef", id.taskRef()).append("outcome", "COMPLETED")
                .append("purpose", id.context().purpose().name()).append("occurredAt", time).append("recordedAt", time));
        db.getCollection(DELIVERY).insertOne(session, new Document("_id", event).append("schemaVersion", 1)
                .append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org).append("eventId", event)
                .append("sinkId", "CANONICAL_PROJECTION").append("status", "PENDING").append("dueAt", time)
                .append("attempts", 0L).append("publisherFence", 0L));
        return Result.PURGED;
    }

    private static boolean matches(Document row, Identity id) {
        return id.organizationId().equals(row.get("organizationId"))
                && id.rootExecutionId().equals(row.get("rootExecutionId"))
                && id.definitionId().equals(row.get("workflowDefinitionId"))
                && Integer.valueOf(id.version()).equals(row.get("workflowVersion"))
                && id.snapshotId().equals(row.get("snapshotId")) && id.taskRef().equals(row.get("taskRef"))
                && Long.valueOf(id.ordinal()).equals(row.get("ordinal"))
                && Long.valueOf(id.wakeGeneration()).equals(row.get("wakeGeneration"))
                && Long.valueOf(id.fence()).equals(row.get("workerFence"));
    }
}
