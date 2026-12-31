package com.app.persistence.admission;

import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Collation;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.app.persistence.admission.TaskOccurrenceStore.OCCURRENCES;
import static com.app.persistence.admission.WorkerLeaseStore.CONCURRENCY_SLOTS;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Projections.include;
import static com.mongodb.client.model.Updates.inc;

/** Dormant native reconciliation visibility only. No retry, release, cancel or business outcome authority. */
final class NativeReconciliationQueue {
    static final String INDEX = "qa_reconciliation_tenant_running_held_keyset";
    private static final Collation BINARY = Collation.builder().locale("simple").build();
    static Document indexKeys() {
        return new Document("organizationId", 1).append("status", 1).append("concurrencySlotHeld", 1).append("_id", 1);
    }

    enum Decision { AVAILABLE, DENIED, UNAVAILABLE }
    enum Reason { UNKNOWN_HELD, PREPARED_LEASE_EXPIRED, STAGED_RETENTION_EXPIRED, PURGED_HELD }
    record Item(String rootId, String attemptId, String definitionId, int version, String state,
                Instant leaseUntil, Reason reason) {}
    /** Continuation is the last inspected root, not last matching row; empty pages may continue. */
    record Page(Decision decision, List<Item> items, String nextAfter) {
        Page { items = List.copyOf(items); }
    }
    @FunctionalInterface interface Authorization {
        boolean canView(ClientSession session, String actor, String organization);
    }
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final AdmissionHmac hmac;
    private final Authorization authorization;
    private final long queryTimeout;

    NativeReconciliationQueue(MongoClient client, String database, Clock clock,
                              AdmissionTransactionRunner.Limits limits, byte[] stableKey, Authorization authorization) {
        db = Objects.requireNonNull(client).getDatabase(database);
        runner = new AdmissionTransactionRunner(client, clock, limits);
        hmac = new AdmissionHmac(stableKey);
        this.authorization = Objects.requireNonNull(authorization);
        queryTimeout = limits.retryBudget().toMillis();
    }

    Page read(String actor, String org, String after, int scanLimit, UUID operation) {
        if (!opaque(actor) || !opaque(org) || (after != null && !opaque(after)) || scanLimit < 1 || scanLimit > 50 || operation == null)
            return absent(Decision.DENIED);
        try {
            if (!ready()) return absent(Decision.UNAVAILABLE);
            String event = hmac.digest("native-reconciliation-list-v1", org, actor, operation.toString());
            var result = runner.run((session, now) -> project(session, actor, org, after, scanLimit, event, now));
            if (!(result instanceof AdmissionTransactionRunner.Committed<Page> committed) || !ready())
                return absent(Decision.UNAVAILABLE);
            return committed.value();
        } catch (RuntimeException unavailable) {
            return absent(Decision.UNAVAILABLE);
        }
    }

    private Page project(ClientSession session, String actor, String org, String after, int size, String event, Instant now) {
        if (!authorization.canView(session, actor, org)) return absent(Decision.DENIED);
        if (db.getCollection(JOURNAL).find(session, eq("_id", event)).projection(include("_id")).first() != null)
            return absent(Decision.UNAVAILABLE);
        Document guard = db.getCollection(GUARDS).find(session, eq("_id", org))
                .projection(include("_id","state","reconciliationReadSequence")).first();
        if (guard == null || !"ACTIVE".equals(guard.get("state"))
                || !(guard.get("reconciliationReadSequence") instanceof Long seq) || seq < 0 || seq == Long.MAX_VALUE)
            return absent(Decision.UNAVAILABLE);
        Bson candidate = and(eq("organizationId", org), eq("status", "RUNNING"), eq("concurrencySlotHeld", true));
        if (after != null) candidate = and(candidate, gt("_id", after));
        // Never read raw result/error/plan/ciphertext bytes. One bounded indexed root scan, one
        // exact _id lookup each for occurrence and separately recorded held slot.
        var roots = db.getCollection(ROOTS).find(session, candidate).hintString(INDEX).collation(BINARY)
                .sort(new Document("_id", 1)).limit(size + 1).maxTime(queryTimeout, TimeUnit.MILLISECONDS)
                .projection(include("_id","organizationId","status","concurrencySlotHeld","workflowDefinitionId",
                        "workflowVersion","workerLeaseUntil","workerFence","wakeGeneration","concurrencySlotEpoch",
                        "taskOccurrenceCursor","taskOccurrenceBlocked","admissionId")).into(new ArrayList<>());
        var items = new ArrayList<Item>();
        int inspected = Math.min(size, roots.size());
        for (int i = 0; i < inspected; i++) {
            Document root = roots.get(i);
            if (!(root.get("_id") instanceof String rootId) || !opaque(rootId)
                    || !org.equals(root.get("organizationId")) || !"RUNNING".equals(root.get("status"))
                    || !Boolean.TRUE.equals(root.get("concurrencySlotHeld"))) return absent(Decision.UNAVAILABLE);
            Item row = inspect(session, org, rootId, root, now);
            if (row != null) items.add(row);
        }
        String next = roots.size() > size ? roots.get(inspected - 1).getString("_id") : null;
        if (db.getCollection(GUARDS).updateOne(session, and(eq("_id", org), eq("state", "ACTIVE"),
                        eq("reconciliationReadSequence", seq)), inc("reconciliationReadSequence", 1L)).getModifiedCount() != 1)
            throw new IllegalStateException("Reconciliation scope changed");
        Date time = Date.from(now);
        db.getCollection(JOURNAL).insertOne(session, new Document("_id", event).append("eventId", event)
                .append("schemaVersion", 1).append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("organizationId", org).append("operationEventKey", "reconciliation-read:" + event)
                .append("operationId", event).append("correlationId", event).append("domain", "EXECUTION")
                .append("action", "RECONCILIATION_ACCESS_AUTHORIZED").append("source", "ADMIN")
                .append("producer", "reconciliation-queue").append("actorKind", "USER").append("actorRef", actor)
                .append("resourceType", "ORGANIZATION_RECONCILIATION").append("resourceId", org)
                .append("outcome", "ACCEPTED").append("occurredAt", time).append("recordedAt", time));
        db.getCollection(DELIVERY).insertOne(session, new Document("_id", event).append("schemaVersion", 1)
                .append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org).append("eventId", event)
                .append("sinkId", "CANONICAL_PROJECTION").append("status", "PENDING").append("dueAt", time)
                .append("attempts", 0L).append("publisherFence", 0L));
        return new Page(Decision.AVAILABLE, items, next);
    }

    private Item inspect(ClientSession session, String org, String rootId, Document root, Instant now) {
        if (!(root.get("workflowDefinitionId") instanceof String definition) || !opaque(definition)
                || !(root.get("workflowVersion") instanceof Integer version) || version < 1
                || !(root.get("workerLeaseUntil") instanceof Date lease)
                || !Long.valueOf(1).equals(root.get("workerFence")) || !Long.valueOf(0).equals(root.get("wakeGeneration"))
                || !(root.get("concurrencySlotEpoch") instanceof Long epoch) || epoch < 1
                || !(root.get("admissionId") instanceof String admission) || !admission.matches("[0-9a-f]{64}"))
            throw new IllegalStateException("Malformed held reconciliation root");
        Document slot = db.getCollection(CONCURRENCY_SLOTS).find(session, and(eq("_id", rootId), eq("organizationId", org)))
                .projection(include("_id","organizationId","rootExecutionId","status","workerFence","wakeGeneration","inventoryEpoch"))
                .hintString("_id_").maxTime(queryTimeout, TimeUnit.MILLISECONDS).first();
        if (slot == null || !rootId.equals(slot.get("rootExecutionId")) || !org.equals(slot.get("organizationId"))
                || !"HELD".equals(slot.get("status")) || !Long.valueOf(1).equals(slot.get("workerFence"))
                || !Long.valueOf(0).equals(slot.get("wakeGeneration")) || !epoch.equals(slot.get("inventoryEpoch")))
            throw new IllegalStateException("Inconsistent held slot");
        String attempt = rootId + ":0";
        Document row = db.getCollection(OCCURRENCES).find(session, and(eq("_id", attempt), eq("organizationId", org)))
                .projection(include("_id","organizationId","rootExecutionId","admissionId","workflowDefinitionId",
                        "workflowVersion","ordinal","wakeGeneration","workerFence","state","nativeEvidenceKind",
                        "nativeCiphertextExpiresAt","nativePurgedAt"))
                .hintString("_id_").maxTime(queryTimeout, TimeUnit.MILLISECONDS).first();
        if (row == null) return null; // no observed occurrence, not a guessed outcome
        if (!org.equals(row.get("organizationId")) || !rootId.equals(row.get("rootExecutionId"))
                || !admission.equals(row.get("admissionId")) || !definition.equals(row.get("workflowDefinitionId"))
                || !Integer.valueOf(version).equals(row.get("workflowVersion")) || !Long.valueOf(0).equals(row.get("ordinal"))
                || !Long.valueOf(0).equals(row.get("wakeGeneration")) || !Long.valueOf(1).equals(row.get("workerFence")))
            throw new IllegalStateException("Inconsistent reconciliation occurrence");
        if (!"NATIVE_HASH_CIPHERTEXT_PROOF_V1".equals(row.get("nativeEvidenceKind"))) return null;
        Object state = row.get("state");
        Reason reason;
        if ("OUTCOME_UNKNOWN".equals(state) && Boolean.TRUE.equals(root.get("taskOccurrenceBlocked"))
                && Long.valueOf(0).equals(root.get("taskOccurrenceCursor"))) reason = Reason.UNKNOWN_HELD;
        else if ("PREPARED".equals(state) && Long.valueOf(0).equals(root.get("taskOccurrenceCursor"))
                && !now.isBefore(lease.toInstant())) reason = Reason.PREPARED_LEASE_EXPIRED;
        else if (NativeClassifiedResultStore.STAGED.equals(state) && Long.valueOf(1).equals(root.get("taskOccurrenceCursor"))
                && row.get("nativeCiphertextExpiresAt") instanceof Date expiry && !now.isBefore(expiry.toInstant()))
            reason = Reason.STAGED_RETENTION_EXPIRED;
        else if (NativeClassifiedPurgeStore.PURGED_STATE.equals(state) && Long.valueOf(1).equals(root.get("taskOccurrenceCursor"))
                && row.get("nativePurgedAt") instanceof Date) reason = Reason.PURGED_HELD;
        else return null;
        return new Item(rootId, attempt, definition, version, (String) state, lease.toInstant(), reason);
    }

    private boolean ready() {
        int seen = 0, valid = 0;
        try (var indexes = db.getCollection(ROOTS).listIndexes().maxTime(queryTimeout, TimeUnit.MILLISECONDS).iterator()) {
            while (indexes.hasNext()) {
                if (++seen > 64) return false;
                Document index = indexes.next();
                if (INDEX.equals(index.get("name")) && index.get("key") instanceof Document keys
                        && new ArrayList<>(indexKeys().entrySet()).equals(new ArrayList<>(keys.entrySet()))
                        && !index.containsKey("partialFilterExpression") && !Boolean.TRUE.equals(index.get("sparse"))
                        && !Boolean.TRUE.equals(index.get("hidden"))
                        && (!index.containsKey("collation") || (index.get("collation") instanceof Document c
                        && "simple".equals(c.get("locale"))))) valid++;
            }
        }
        return valid == 1;
    }

    private static boolean opaque(String value) { return value != null && value.matches("[A-Za-z0-9_-]{1,128}"); }
    private static Page absent(Decision decision) { return new Page(decision, List.of(), null); }
}
