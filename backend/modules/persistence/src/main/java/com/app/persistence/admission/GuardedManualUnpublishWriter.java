package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Collation;
import org.bson.Document;
import org.bson.types.ObjectId;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Projections.include;
import static com.mongodb.client.model.Updates.*;

/**
 * Narrow guarded unpublish writer for an explicit MANUAL current draft and pinned
 * published snapshot with no trigger/form registrations. Never changes any
 * numerical workflow version, graph, registration, queue or external provider.
 * Cutover certificate and READY actor/tenant guards are externally provisioned.
 */
public final class GuardedManualUnpublishWriter {
    static final String SCHEMA_MARKER = "manual-unpublish-schema-v1";
    static final String CUTOVER_MARKER = "manual-unpublish-cutover-v1";
    static final String VERSION_INDEX = "org_workflow_version_unique";
    static final String TRIGGER_LOOKUP = "trigger_workflow_definition_lookup";
    static final String FORM_LOOKUP = "workflow_env";
    private static final String JOURNAL = AcceptedRootPublication.JOURNAL;
    private static final String DELIVERY = AcceptedRootPublication.DELIVERY;
    private static final Collation BINARY = Collation.builder().locale("simple").build();
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final SourceAuthorityPreparation source;
    private final ScopedSourceWriteFence fence;
    private final AdmissionHmac hmac;

    public GuardedManualUnpublishWriter(MongoClient client, String database, byte[] stableAuditKey) {
        this(client, database, Clock.systemUTC(), new AdmissionTransactionRunner.Limits(2, 2, Duration.ofSeconds(20)),
                stableAuditKey);
    }

    GuardedManualUnpublishWriter(MongoClient client, String database, Clock clock,
                                AdmissionTransactionRunner.Limits limits, byte[] stableAuditKey) {
        if (stableAuditKey == null || stableAuditKey.length != 32 || database == null || database.isBlank())
            throw new IllegalArgumentException("Guarded manual unpublish unavailable.");
        db = Objects.requireNonNull(client).getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        runner = new AdmissionTransactionRunner(client, clock, limits);
        source = new SourceAuthorityPreparation(client, database);
        fence = new ScopedSourceWriteFence(client, database);
        hmac = new AdmissionHmac(stableAuditKey);
    }

    public enum Status { ACCEPTED, DENIED, CONFLICT, UNSUPPORTED, UNAVAILABLE, RECONCILIATION_REQUIRED }
    /** Receipt of this immutable committed transition, not a current graph disclosure or cancellation. */
    public record Result(Status status, String eventId, Integer draftVersion, Integer previousPublishedVersion,
                         Instant committedUpdatedAt) {}
    private static Result none(Status status) { return new Result(status, null, null, null, null); }

    public Result unpublish(ObjectId actor, String organization, String sessionHash, String workflowId,
                            Integer expectedDraftVersion, Integer expectedPublishedVersion, Instant expectedUpdatedAt) {
        final SourceAuthorityPreparation.BoundContext context;
        if (!canonicalId(workflowId) || workflowId.startsWith("draft_") || expectedDraftVersion == null
                || expectedDraftVersion < 1 || expectedPublishedVersion == null || expectedPublishedVersion < 1
                || expectedUpdatedAt == null || expectedUpdatedAt.getNano() % 1_000_000 != 0) return none(Status.DENIED);
        try {
            context = new SourceAuthorityPreparation.BoundContext(actor, organization, sessionHash);
            verifyIndexes();
        } catch (RuntimeException unavailable) { return none(Status.UNAVAILABLE); }

        UUID operation = UUID.randomUUID();
        String operationKey = hmac.digest("manual-unpublish-operation-v1", organization, actor.toHexString(), operation.toString());
        String fingerprint = hmac.digest("manual-unpublish-request-v1", organization, actor.toHexString(), workflowId,
                expectedDraftVersion.toString(), expectedPublishedVersion.toString(), expectedUpdatedAt.toString());
        final AdmissionTransactionRunner.Result<Result> result;
        try {
            result = runner.run((session, now) -> execute(session, now, context, workflowId, expectedDraftVersion,
                    expectedPublishedVersion, expectedUpdatedAt, operationKey, fingerprint));
        } catch (RuntimeException uncertain) { return none(Status.RECONCILIATION_REQUIRED); }
        if (result instanceof AdmissionTransactionRunner.Committed<Result> committed) return committed.value();
        return none(result instanceof AdmissionTransactionRunner.Uncertain<?> ? Status.RECONCILIATION_REQUIRED : Status.UNAVAILABLE);
    }

    private Result execute(ClientSession session, Instant now, SourceAuthorityPreparation.BoundContext context,
                           String workflowId, int expectedDraft, int expectedPublished, Instant expectedUpdated,
                           String operationKey, String fingerprint) {
        if (!source.hasCurrentOrganizationAdmin(session, context, now)) return none(Status.DENIED);
        var schema = db.getCollection(AcceptedRootPublication.SCHEMA);
        require(schemaMarker().equals(schema.find(session, eq("_id", SCHEMA_MARKER)).hintString("_id_")
                .maxTime(5, TimeUnit.SECONDS).first()));
        require(cutoverMarker().equals(schema.find(session, eq("_id", CUTOVER_MARKER)).hintString("_id_")
                .maxTime(5, TimeUnit.SECONDS).first()));

        String org = context.organization();
        var definitions = db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS);
        Object mappedId = mapped(workflowId);
        var rows = definitions.find(session, or(eq("_id", mappedId), eq("_id", workflowId)))
                .projection(include("_id", "organizationId", "status", "draftVersion", "publishedVersion",
                        "updatedAt", "hasUnpublishedChanges", "trigger.type"))
                .collation(BINARY).hintString("_id_").limit(2).maxTime(5, TimeUnit.SECONDS).into(new ArrayList<>());
        if (rows.size() != 1 || !mappedId.equals(rows.getFirst().get("_id"))
                || !org.equals(rows.getFirst().get("organizationId"))) return none(Status.DENIED);
        var draft = rows.getFirst();
        if (!"PUBLISHED".equals(draft.get("status")) || !Integer.valueOf(expectedDraft).equals(draft.get("draftVersion"))
                || !Integer.valueOf(expectedPublished).equals(draft.get("publishedVersion"))
                || !Date.from(expectedUpdated).equals(draft.get("updatedAt"))
                || !(draft.get("hasUnpublishedChanges") instanceof Boolean)) return none(Status.CONFLICT);
        if (!manual(draft)) return none(Status.UNSUPPORTED);

        // Resolve a single exact authoritative PUBLISHED numeric history row.
        // Alternate BSON identity types are included to detect malformed duplicate authority.
        var snapshots = db.getCollection(CollectionNames.WORKFLOW_VERSIONS).find(session,
                        and(or(eq("organizationId", org), eq("organizationId", mapped(org))),
                                or(eq("workflowDefinitionId", workflowId), eq("workflowDefinitionId", mappedId)),
                                eq("version", expectedPublished)))
                .projection(include("_id", "organizationId", "workflowDefinitionId", "version", "snapshotType", "trigger.type"))
                .collation(BINARY).hintString(VERSION_INDEX).limit(2).maxTime(5, TimeUnit.SECONDS).into(new ArrayList<>());
        require(snapshots.size() == 1);
        var snapshot = snapshots.getFirst();
        require(org.equals(snapshot.get("organizationId")) && workflowId.equals(snapshot.get("workflowDefinitionId"))
                && Integer.valueOf(expectedPublished).equals(snapshot.get("version"))
                && "PUBLISHED".equals(snapshot.get("snapshotType")) && validStoredId(snapshot.get("_id")));
        if (!manual(snapshot)) return none(Status.UNSUPPORTED);

        // Conservative empty-set policy: even inactive/historical registrations or malformed
        // ObjectId-valued references require operator reconciliation. Never cancel vendor,
        // scheduler, form or MCP state here. The externally certified cutover and tenant
        // guard must serialize any future writer that could insert those rows.
        var ref = or(eq("workflowDefinitionId", workflowId), eq("workflowDefinitionId", mappedId));
        if (db.getCollection(CollectionNames.TRIGGER_REGISTRATIONS).find(session, ref)
                .projection(include("_id")).collation(BINARY).hintString(TRIGGER_LOOKUP).limit(1)
                .maxTime(5, TimeUnit.SECONDS).first() != null
                || db.getCollection(CollectionNames.FORM_REGISTRATIONS).find(session, ref)
                .projection(include("_id")).collation(BINARY).hintString(FORM_LOOKUP).limit(1)
                .maxTime(5, TimeUnit.SECONDS).first() != null) return none(Status.UNSUPPORTED);

        var prior = db.getCollection(JOURNAL).find(session, and(eq("partitionType", "VERIFIED_ORG"),
                        eq("partitionScopeId", org), eq("operationEventKey", operationKey)))
                .projection(include("_id")).collation(BINARY).hintString(AcceptedRootPublication.EVENT_INDEX)
                .limit(1).maxTime(5, TimeUnit.SECONDS).first();
        if (prior != null) return none(Status.CONFLICT); // no blind HTTP replay or new successful identity

        Date oldTime = Date.from(expectedUpdated);
        Date recorded = Date.from(now);
        if (recorded.before(oldTime)) throw new ScopedSourceWriteFence.NotReady();
        // Never let a same-millisecond state change keep the previous optimistic revision.
        Date updated = recorded.equals(oldTime) ? new Date(Math.addExact(oldTime.getTime(), 1L)) : recorded;
        String actor = context.actor().toHexString();
        fence.fenceMutation(session, List.of(ScopedSourceWriteFence.Scope.actor(context.actor()),
                ScopedSourceWriteFence.Scope.organization(org)));

        var expected = and(eq("_id", mappedId), eq("organizationId", org), eq("status", "PUBLISHED"),
                eq("draftVersion", expectedDraft), eq("publishedVersion", expectedPublished), eq("updatedAt", oldTime),
                eq("hasUnpublishedChanges", draft.get("hasUnpublishedChanges")), eq("trigger.type", "MANUAL"));
        require(definitions.updateOne(session, expected, combine(set("status", "DRAFT"), unset("publishedVersion"),
                set("hasUnpublishedChanges", true), set("updatedAt", updated), set("lastModifiedBy", actor)))
                .getModifiedCount() == 1);

        String eventId = UUID.randomUUID().toString();
        // Keep exactly one Antigravity UNPUBLISHED view row in its existing collection.
        // Omit unclassified workflow name/email/note and graph values. The same event ID
        // across collections is the correlation, not a second workflow version or duplicate view row.
        var existingView = new Document("_id", eventId).append("organizationId", org)
                .append("workflowDefinitionId", workflowId).append("action", "UNPUBLISHED")
                .append("actorUserId", actor).append("version", expectedDraft)
                .append("summary", "Unpublished workflow (was v" + expectedPublished + ")")
                .append("changes", List.of(new Document("field", "status").append("changeType", "MODIFIED")
                        .append("detail", "Status changed from PUBLISHED (v" + expectedPublished + ") to DRAFT")))
                .append("timestamp", recorded);
        db.getCollection(CollectionNames.WORKFLOW_AUDIT_LOGS).insertOne(session, existingView);

        db.getCollection(JOURNAL).insertOne(session, new Document("_id", eventId).append("eventId", eventId)
                .append("schemaVersion", 1).append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("organizationId", org).append("operationEventKey", operationKey).append("operationFingerprint", fingerprint)
                .append("operationId", eventId).append("correlationId", eventId).append("domain", "WORKFLOW")
                .append("action", "WORKFLOW_UNPUBLISHED").append("source", "STUDIO").append("producer", "manual-unpublish-source-writer")
                .append("actorKind", "USER").append("actorRef", actor).append("resourceType", "WORKFLOW_DEFINITION")
                .append("resourceId", workflowId).append("workflowId", workflowId)
                .append("sourceDraftVersion", expectedDraft).append("previousPublishedVersion", expectedPublished)
                .append("committedUpdatedAt", updated).append("outcome", "ACCEPTED")
                .append("occurredAt", recorded).append("recordedAt", recorded));
        db.getCollection(DELIVERY).insertOne(session, new Document("_id", eventId).append("schemaVersion", 1)
                .append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("eventId", eventId).append("sinkId", "CANONICAL_PROJECTION").append("status", "PENDING")
                .append("dueAt", recorded).append("attempts", 0L).append("publisherFence", 0L));

        return new Result(Status.ACCEPTED, eventId, expectedDraft, expectedPublished, updated.toInstant());
    }

    static Document schemaMarker() {
        return new Document("_id", SCHEMA_MARKER).append("state", "PREPARATION_SCHEMA").append("protocol", 1)
                .append("memberIndex", SourceAuthorityPreparation.MEMBER_INDEX).append("versionIndex", VERSION_INDEX)
                .append("triggerLookup", TRIGGER_LOOKUP).append("formLookup", FORM_LOOKUP)
                .append("auditView", CollectionNames.WORKFLOW_AUDIT_LOGS)
                .append("auditViewWorkflowIndex", "org_workflow_timestamp_idx").append("auditViewOrgIndex", "org_timestamp_idx")
                .append("journal", JOURNAL).append("journalIdentityIndex", AcceptedRootPublication.EVENT_INDEX)
                .append("journalEventIndex", "eventId_1").append("delivery", DELIVERY)
                .append("deliveryIdentityIndex", AcceptedRootPublication.DELIVERY_INDEX);
    }

    private static Document cutoverMarker() {
        return new Document("_id", CUTOVER_MARKER).append("state", "READY").append("protocol", 1)
                .append("legacySourceWritesDisabled", true).append("legacyWritersDrained", true)
                .append("allAffectedWritersCoordinated", true).append("registrationWritersCoordinated", true)
                .append("externalAndSchedulerWritersDrained", true);
    }

    private record IndexContract(Document keys, boolean unique) {}

    /** At most one bounded scan per collection; no unbounded collection fallback. */
    private void verifyIndexes() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        requireIndexes(CollectionNames.ORGANIZATION_MEMBERSHIPS, Map.of(SourceAuthorityPreparation.MEMBER_INDEX,
                new IndexContract(new Document("userId", 1).append("organizationId", 1), true)), deadline);
        requireIndexes(CollectionNames.WORKFLOW_VERSIONS, Map.of(VERSION_INDEX,
                new IndexContract(new Document("organizationId", 1).append("workflowDefinitionId", 1).append("version", 1), true)), deadline);
        requireIndexes(CollectionNames.TRIGGER_REGISTRATIONS, Map.of(TRIGGER_LOOKUP,
                new IndexContract(new Document("workflowDefinitionId", 1), false)), deadline);
        requireIndexes(CollectionNames.FORM_REGISTRATIONS, Map.of(FORM_LOOKUP,
                new IndexContract(new Document("workflowDefinitionId", 1).append("environment", 1), true)), deadline);
        requireIndexes(CollectionNames.WORKFLOW_AUDIT_LOGS, Map.of(
                "org_workflow_timestamp_idx", new IndexContract(new Document("organizationId", 1)
                        .append("workflowDefinitionId", 1).append("timestamp", -1), false),
                "org_timestamp_idx", new IndexContract(new Document("organizationId", 1).append("timestamp", -1), false)), deadline);
        requireIndexes(JOURNAL, Map.of(
                AcceptedRootPublication.EVENT_INDEX, new IndexContract(new Document("partitionType", 1)
                        .append("partitionScopeId", 1).append("operationEventKey", 1), true),
                "eventId_1", new IndexContract(new Document("eventId", 1), true)), deadline);
        requireIndexes(DELIVERY, Map.of(AcceptedRootPublication.DELIVERY_INDEX, new IndexContract(new Document("partitionType", 1)
                .append("partitionScopeId", 1).append("eventId", 1).append("sinkId", 1), true)), deadline);
    }

    private void requireIndexes(String collection, Map<String, IndexContract> contracts, long deadline) {
        int seen = 0;
        Set<String> matched = new HashSet<>();
        try (var cursor = db.getCollection(collection).listIndexes()
                .maxTime(Math.min(5_000L, remainingMillis(deadline)), TimeUnit.MILLISECONDS).iterator()) {
            while (cursor.hasNext()) {
                remainingMillis(deadline);
                var index = cursor.next();
                require(++seen <= 64);
                if (!(index.get("name") instanceof String name)) throw new ScopedSourceWriteFence.NotReady();
                var contract = contracts.get(name);
                if (contract == null) continue;
                require(index.get("key") instanceof Document actual
                        && new ArrayList<>(actual.entrySet()).equals(new ArrayList<>(contract.keys().entrySet()))
                        && Boolean.TRUE.equals(index.get("unique")) == contract.unique()
                        && !Boolean.TRUE.equals(index.get("hidden")) && !Boolean.TRUE.equals(index.get("sparse"))
                        && !index.containsKey("partialFilterExpression") && !index.containsKey("expireAfterSeconds")
                        && (!index.containsKey("collation") || (index.get("collation") instanceof Document collation
                            && "simple".equals(collation.get("locale")))));
                require(matched.add(name));
            }
        }
        remainingMillis(deadline);
        require(matched.equals(contracts.keySet()));
    }

    private static long remainingMillis(long deadline) {
        long remaining = deadline - System.nanoTime();
        require(remaining > 0L);
        return Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining));
    }

    private static boolean manual(Document row) {
        return row.get("trigger") instanceof Document trigger && "MANUAL".equals(trigger.get("type"));
    }

    private static boolean canonicalId(String value) {
        return value != null && value.matches("[A-Za-z0-9_-]{1,128}")
                && (!ObjectId.isValid(value) || new ObjectId(value).toHexString().equals(value));
    }

    private static Object mapped(String value) { return ObjectId.isValid(value) ? new ObjectId(value) : value; }
    private static boolean validStoredId(Object value) {
        return value instanceof ObjectId || value instanceof String string && canonicalId(string) && !ObjectId.isValid(string);
    }

    private static void require(boolean condition) { if (!condition) throw new ScopedSourceWriteFence.NotReady(); }
}
