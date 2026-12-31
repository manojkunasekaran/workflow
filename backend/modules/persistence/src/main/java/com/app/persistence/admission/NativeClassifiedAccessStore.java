package com.app.persistence.admission;

import com.app.crypto.payload.ClassifiedPayloadLifecycle;
import com.app.crypto.payload.ClassifiedPayloadLifecycle.*;
import com.app.crypto.payload.ClassifiedPayloadProtection;
import com.app.crypto.payload.ClassifiedPayloadProtection.Envelope;
import com.app.crypto.payload.ClassifiedPayloadProtection.ManagedKeyProvider;
import com.app.crypto.payload.NativeHashResult.Identity;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.bson.types.Binary;

import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Date;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.app.persistence.admission.TaskOccurrenceStore.OCCURRENCES;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.inc;

/** Dormant single-native-occurrence recovery read. No route, real grant provider, or KMS wiring. */
final class NativeClassifiedAccessStore {
    record Authority(Grant grant, KeyMetadata key) {}
    @FunctionalInterface interface Authorization {
        /** Independently resolve the exact actor/resource/purpose grant and key state in this session. */
        Authority resolve(ClientSession session, String actor, Identity identity, String keyVersion);
    }

    private record Snapshot(Intent intent, Envelope envelope, Instant expires, Instant grantExpiry,
                            long accessRevision) {}
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final AdmissionHmac hmac;
    private final Clock clock;
    private final RetentionLimits retention;
    private final Authorization authorization;
    private final ManagedKeyProvider keys;

    NativeClassifiedAccessStore(MongoClient client, String database, Clock clock,
                                AdmissionTransactionRunner.Limits limits, byte[] stableKey,
                                RetentionLimits retention, Authorization authorization, ManagedKeyProvider keys) {
        db = Objects.requireNonNull(client).getDatabase(database);
        runner = new AdmissionTransactionRunner(client, clock, limits);
        this.clock = Objects.requireNonNull(clock);
        hmac = new AdmissionHmac(stableKey);
        this.retention = Objects.requireNonNull(retention);
        this.authorization = Objects.requireNonNull(authorization);
        this.keys = Objects.requireNonNull(keys);
    }

    /**
     * One server-issued operation, one durable authorization, no replayed plaintext.
     * Caller owns returned bytes and must clear them. No KMS inside retriable transactions.
     */
    Optional<byte[]> open(String actor, Identity identity, UUID operation) {
        if (actor == null || !actor.matches("[A-Za-z0-9_-]{1,128}") || identity == null
                || identity.ordinal() != 0 || operation == null) return Optional.empty();
        byte[] plaintext = null;
        try {
            String event = hmac.digest("native-payload-open-v1", actor, identity.context().tenantId(),
                    identity.context().resourceId(), operation.toString());
            var result = runner.run((session, now) -> authorizeAndRecord(session, actor, identity, event, now));
            if (!(result instanceof AdmissionTransactionRunner.Committed<Snapshot> committed)
                    || committed.value() == null) return Optional.empty();
            Snapshot allowed = committed.value();
            if (!current(actor, identity, allowed)) return Optional.empty();
            var protection = new ClassifiedPayloadProtection(keys,
                    (action, context) -> action == ClassifiedPayloadProtection.Action.OPEN
                            && identity.context().equals(context), 64);
            plaintext = protection.open(identity.context(), allowed.envelope());
            if (!nativeFormat(plaintext) || !current(actor, identity, allowed)) return Optional.empty();
            byte[] transferred = plaintext;
            plaintext = null;
            return Optional.of(transferred);
        } catch (RuntimeException denied) {
            return Optional.empty();
        } finally {
            if (plaintext != null) Arrays.fill(plaintext, (byte) 0);
        }
    }

    private boolean current(String actor, Identity identity, Snapshot allowed) {
        var result = runner.run((session, now) -> snapshot(session, actor, identity, now));
        if (!(result instanceof AdmissionTransactionRunner.Committed<Snapshot> committed)
                || committed.value() == null) return false;
        Snapshot fresh = committed.value();
        return allowed.intent().equals(fresh.intent()) && allowed.expires().equals(fresh.expires())
                && allowed.grantExpiry().equals(fresh.grantExpiry()) && allowed.accessRevision() == fresh.accessRevision()
                && same(allowed.envelope(), fresh.envelope()) && clock.instant().isBefore(fresh.expires())
                && clock.instant().isBefore(fresh.grantExpiry());
    }

    private Snapshot authorizeAndRecord(ClientSession session, String actor, Identity id, String event, Instant now) {
        Snapshot allowed = snapshot(session, actor, id, now);
        if (allowed == null || db.getCollection(JOURNAL).find(session, eq("_id", event)).first() != null) return null;
        String org = id.organizationId(), attempt = id.rootExecutionId() + ":0";
        Document guard = db.getCollection(GUARDS).find(session, eq("_id", org)).first();
        Document row = db.getCollection(OCCURRENCES).find(session, eq("_id", attempt)).first();
        if (guard == null || row == null || !(guard.get("classifiedAccessSequence") instanceof Long serial)
                || serial < 0 || serial == Long.MAX_VALUE
                || !(row.get("nativeAccessSequence") instanceof Long occurrenceSerial)
                || occurrenceSerial < 0 || occurrenceSerial == Long.MAX_VALUE) return null;
        // Grant and key writers must coordinate on this same guard; payload lifecycle writers
        // must touch the same occurrence. Both writes conflict with stale snapshots.
        if (db.getCollection(GUARDS).updateOne(session, and(eq("_id", org), eq("state", "ACTIVE"),
                eq("classifiedAccessRevision", allowed.accessRevision()), eq("classifiedAccessSequence", serial)),
                inc("classifiedAccessSequence", 1L)).getModifiedCount() != 1)
            throw new IllegalStateException("Classified authority changed");
        if (db.getCollection(OCCURRENCES).updateOne(session, and(eq("_id", attempt), eq("organizationId", org),
                eq("nativePayloadRevision", allowed.intent().payloadRevision()), eq("nativeAccessSequence", occurrenceSerial)),
                inc("nativeAccessSequence", 1L)).getModifiedCount() != 1)
            throw new IllegalStateException("Classified payload changed");
        Date time = Date.from(now);
        db.getCollection(JOURNAL).insertOne(session, new Document("_id", event).append("eventId", event)
                .append("schemaVersion", 1).append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("organizationId", org).append("operationEventKey", "native-open:" + event)
                .append("operationId", event).append("correlationId", event).append("domain", "SECURITY")
                .append("action", "CLASSIFIED_PAYLOAD_ACCESS_AUTHORIZED").append("source", "RECOVERY")
                .append("producer", "native-classified-access").append("actorKind", "SERVICE").append("actorRef", actor)
                .append("resourceType", "TASK_OCCURRENCE").append("resourceId", attempt)
                .append("rootRunId", id.rootExecutionId()).append("workflowVersion", id.version())
                .append("taskRef", id.taskRef()).append("outcome", "ACCEPTED")
                .append("purpose", id.context().purpose().name()).append("occurredAt", time).append("recordedAt", time));
        db.getCollection(DELIVERY).insertOne(session, new Document("_id", event).append("schemaVersion", 1)
                .append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org).append("eventId", event)
                .append("sinkId", "CANONICAL_PROJECTION").append("status", "PENDING").append("dueAt", time)
                .append("attempts", 0L).append("publisherFence", 0L));
        return allowed;
    }

    private Snapshot snapshot(ClientSession session, String actor, Identity id, Instant now) {
        String org = id.organizationId(), attempt = id.rootExecutionId() + ":0";
        Document row = db.getCollection(OCCURRENCES).find(session, and(eq("_id", attempt), eq("organizationId", org))).first();
        Document root = db.getCollection(ROOTS).find(session, and(eq("_id", id.rootExecutionId()), eq("organizationId", org))).first();
        Document guard = db.getCollection(GUARDS).find(session, eq("_id", org)).first();
        if (row == null || root == null || guard == null || !org.equals(guard.get("_id"))
                || !"ACTIVE".equals(guard.get("state")) || !(guard.get("classifiedAccessRevision") instanceof Long revision)
                || revision < 1 || !(row.get("nativePayloadRevision") instanceof Long payloadRevision) || payloadRevision < 1
                || !(row.get("nativeLegalHold") instanceof Boolean hold)
                || !matches(row, id) || !org.equals(root.get("organizationId")) || !id.rootExecutionId().equals(root.get("_id"))
                || !id.definitionId().equals(root.get("workflowDefinitionId")) || !Integer.valueOf(id.version()).equals(root.get("workflowVersion"))
                || !"RUNNING".equals(root.get("status")) || !Long.valueOf(1).equals(root.get("taskOccurrenceCursor"))
                || root.containsKey("taskOccurrenceBlocked") || !(root.get(NativeClassifiedResultStore.PLAN) instanceof Document plan)
                || !matches(plan, id) || !Objects.equals(root.get("admissionId"), row.get("admissionId"))
                || !Objects.equals(plan.get("admissionId"), row.get("admissionId"))
                || !Objects.equals(plan.get("workflowId"), row.get("workflowId"))
                || !NativeClassifiedResultStore.STAGED.equals(row.get("state"))
                || !"NATIVE_HASH_CIPHERTEXT_PROOF_V1".equals(row.get("nativeEvidenceKind"))
                || !(row.get("resolvedAt") instanceof Date created) || !(row.get("nativeCiphertextExpiresAt") instanceof Date expires)
                || !(row.get("nativeCiphertext") instanceof Document enc)
                || !Integer.valueOf(1).equals(enc.get("formatVersion"))
                || !"WORKFLOW_RECOVERY".equals(enc.get("purpose")) || !"CLASSIFIED_WORKFLOW_DATA".equals(enc.get("classification"))
                || !id.context().payloadId().equals(enc.get("payloadId")) || !(enc.get("keyVersion") instanceof String version)
                || !(enc.get("wrappedDataKey") instanceof Binary wrapped) || !(enc.get("nonce") instanceof Binary nonce)
                || !(enc.get("ciphertext") instanceof Binary ciphertext) || ciphertext.getData().length != 80) return null;
        Envelope envelope = new Envelope(1, version, wrapped.getData(), nonce.getData(), ciphertext.getData());
        Authority scope = authorization.resolve(session, actor, id, version);
        if (scope == null || scope.grant() == null || scope.key() == null
                || scope.grant().authorityRevision() != revision) return null;
        Intent intent = new Intent(actor, id.context(), Operation.OPEN, revision, payloadRevision, scope.key().revision());
        var metadata = new PayloadMetadata(id.context(), version, created.toInstant(), expires.toInstant(),
                PayloadState.STORED, hold, payloadRevision);
        if (ClassifiedPayloadLifecycle.evaluate(intent, scope.grant(), metadata, scope.key(), retention, now)
                != ClassifiedPayloadLifecycle.Decision.ELIGIBLE_FOR_FENCED_OPERATION) return null;
        return new Snapshot(intent, envelope, expires.toInstant(), scope.grant().validUntil(), revision);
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

    private static boolean nativeFormat(byte[] bytes) {
        if (bytes.length != 64) return false;
        for (byte b : bytes) if (!(b >= '0' && b <= '9') && !(b >= 'a' && b <= 'f')) return false;
        return true;
    }

    private static boolean same(Envelope a, Envelope b) {
        return a.formatVersion() == b.formatVersion() && a.keyVersion().equals(b.keyVersion())
                && Arrays.equals(a.wrappedDataKey(), b.wrappedDataKey()) && Arrays.equals(a.nonce(), b.nonce())
                && Arrays.equals(a.ciphertext(), b.ciphertext());
    }
}
