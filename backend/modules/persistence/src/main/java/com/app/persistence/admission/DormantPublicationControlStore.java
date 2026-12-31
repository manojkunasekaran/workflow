package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Collation;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Indexes.ascending;
import static com.mongodb.client.model.Projections.include;
import static com.mongodb.client.model.Updates.*;

/**
 * Dormant publication desired-state proof. Default factory never updates actual source.
 * Explicit QA-only source-fenced factory advances the mapped pointer, never immutable snapshots,
 * trigger registrations or external bindings. No API/bean/dispatcher.
 * Staged readiness and authority are independently provisioned by a trusted migration.
 */
public final class DormantPublicationControlStore {
    static final String CONTROLS = "staged_publication_controls";
    static final String AUTHORITIES = "staged_publication_authorities";
    static final String OPERATIONS = "staged_publication_operations";
    static final String RECONCILIATION = "staged_publication_reconciliation";
    static final String JOURNAL = ManualAdmissionStore.JOURNAL;
    static final String DELIVERY = ManualAdmissionStore.DELIVERY;
    private static final String VERSION_INDEX = MongoManualAdmissionAuthorization.VERSION_INDEX;
    private static final Collation BINARY = Collation.builder().locale("simple").build();
    private static final int MAX_INDEXES = 64;
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final AdmissionHmac identity;
    private final long queryTimeoutMs;
    private final SourceBinding source;
    private record SourceBinding(ScopedSourceWriteFence fence, MongoManualAdmissionAuthorization authorization,
                                 MongoManualAdmissionAuthorization.VerifiedActor actor) {}
    private static final String SOURCE_MODE = "SOURCE_POINTER_QA";

    private DormantPublicationControlStore(MongoClient client, String database, Clock clock,
                                           AdmissionTransactionRunner.Limits limits,
                                           byte[] stablePublicationKey, long queryTimeoutMs, SourceBinding source) {
        db = client.getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        runner = new AdmissionTransactionRunner(client, clock, limits);
        identity = new AdmissionHmac(stablePublicationKey);
        this.queryTimeoutMs = queryTimeoutMs;
        this.source = source;
    }

    /**
     * Inspect the authoritative immutable version index before opening. Never create indexes
     * in this path. Operational DDL/write freeze still required for staged readiness.
     */
    public static Optional<DormantPublicationControlStore> openVerified(
            MongoClient client, String database, Clock trustedClock,
            AdmissionTransactionRunner.Limits limits, byte[] stablePublicationKey, Duration queryTimeout) {
        Objects.requireNonNull(client);
        long timeout = Objects.requireNonNull(queryTimeout).toMillis();
        if (timeout < 1) throw new IllegalArgumentException("Positive query budget required");
        var store = new DormantPublicationControlStore(client, database, trustedClock, limits, stablePublicationKey, timeout, null);
        try {
            return store.versionIndexReady() ? Optional.of(store) : Optional.empty();
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    /** Explicit staged QA-only mode. Actual admin/readiness plus independent scoped approval are required.
     * No fallback from this factory to shadow state or unfenced source writers. */
    static Optional<DormantPublicationControlStore> openSourceFenced(MongoClient client, String database,
            Clock trustedClock, AdmissionTransactionRunner.Limits limits, byte[] stablePublicationKey,
            MongoManualAdmissionAuthorization.VerifiedActor actor, Duration queryTimeout) {
        return MongoManualAdmissionAuthorization.openVerified(client, database, actor, queryTimeout)
                .map(auth -> new DormantPublicationControlStore(client, database, trustedClock, limits,
                        stablePublicationKey, queryTimeout.toMillis(),
                        new SourceBinding(new ScopedSourceWriteFence(client, database), auth, actor)));
    }

    private String modeDomain(String shadow, String pointer) { return source == null ? shadow : pointer; }
    private String eventAction() { return modeDomain("PUBLICATION_DESIRED_STAGED", "PUBLICATION_SOURCE_POINTER_QA"); }
    private boolean modeMatches(Document control) {
        return source == null ? !control.containsKey("sourceMode") : SOURCE_MODE.equals(control.get("sourceMode"))
                && Objects.equals(control.get("desiredVersion"), control.get("expectedSourceVersion"))
                && ("PUBLISHED".equals(control.get("desiredState")) ? "PUBLISHED" : "DRAFT").equals(control.get("expectedSourceStatus"));
    }

    public enum Action { PUBLISH_APPROVED, UNPUBLISH }
    public enum Desired { PUBLISHED, UNPUBLISHED }
    public enum Decision { ACCEPTED, REPLAYED, DENIED, CONFLICT, UNAVAILABLE }
    /**
     * All identity/revision/pin fields supplied by trusted server-side ingress, not bound
     * from arbitrary client claims. In particular, approvedVersion is selected by a
     * reviewed staging authority, not by an end user's choice of historical version.
     */
    public record Command(String organizationId, String actorRef, String workflowId,
                          long authorityRevision, long expectedRevision, long expectedGeneration,
                          Action action, Integer approvedVersion, String idempotencyKey) {
        public Command {
            requireCanonical(organizationId);
            requireCanonical(actorRef);
            requireCanonical(workflowId);
            Objects.requireNonNull(action);
            if (authorityRevision < 1 || expectedRevision < 1 || expectedGeneration < 0
                    || (action == Action.PUBLISH_APPROVED && (approvedVersion == null || approvedVersion < 1))
                    || (action == Action.UNPUBLISH && approvedVersion != null))
                throw new IllegalArgumentException("Invalid publication transition");
            if (idempotencyKey == null || idempotencyKey.isBlank()
                    || !StandardCharsets.UTF_8.newEncoder().canEncode(idempotencyKey)
                    || idempotencyKey.getBytes(StandardCharsets.UTF_8).length > 128)
                throw new IllegalArgumentException("Invalid idempotency key");
        }
        @Override public String toString() { return "PublicationControlCommand[redacted]"; }
    }
    /** Only accepted/replayed operations return verified staged metadata. */
    public record Outcome(Decision decision, Long revision, Long generation, Desired desired,
                          Integer version, String eventId) {}
    private static Outcome none(Decision decision) { return new Outcome(decision, null, null, null, null, null); }

    /** Unknown commits are unavailable; reconcile using exactly the same scoped command. */
    public Outcome transition(Command command) {
        Objects.requireNonNull(command);
        String operation = identity.digest(modeDomain("publication-command-v1", "publication-source-command-v1"), command.organizationId(), command.actorRef(),
                command.workflowId(), command.idempotencyKey());
        String fingerprint = identity.digest(modeDomain("publication-fingerprint-v1", "publication-source-fingerprint-v1"), command.organizationId(), command.actorRef(),
                command.workflowId(), Long.toString(command.authorityRevision()), Long.toString(command.expectedRevision()),
                Long.toString(command.expectedGeneration()), command.action().name(), Objects.toString(command.approvedVersion(), "none"));
        var result = runner.run((session, now) -> execute(session, now, command, operation, fingerprint));
        if (result instanceof AdmissionTransactionRunner.Committed<Outcome> committed) return committed.value();
        return none(Decision.UNAVAILABLE);
    }

    private Outcome execute(ClientSession session, Instant now, Command command, String operation, String fingerprint) {
        String org = command.organizationId(), workflow = command.workflowId(), actor = command.actorRef();
        if (source != null && !source.authorization.canAdministerPublication(session, org, actor)) return none(Decision.DENIED);
        String controlId = controlKey(org, workflow);
        String authorityId = authorityKey(org, workflow, actor);
        // Exact scalar check after _id point lookups prevents Mongo array-element equality surprises.
        Document authority = one(session, AUTHORITIES, authorityId, org, workflow);
        if (!validAuthority(authority, command, authorityId)) return none(Decision.DENIED);
        Document existing = one(session, OPERATIONS, operation, org, workflow);
        if (existing != null) {
            if (source != null) {
                Document current = one(session, CONTROLS, controlId, org, workflow);
                if (!validControl(current, controlId, org, workflow) || !modeMatches(current))
                    return none(Decision.UNAVAILABLE);
            }
            return replay(session, command, operation, fingerprint, existing);
        }

        Document control = one(session, CONTROLS, controlId, org, workflow);
        if (!validControl(control, controlId, org, workflow) || !modeMatches(control)) return none(Decision.UNAVAILABLE);
        long revision = control.getLong("revision"), generation = control.getLong("generation");
        if (revision != command.expectedRevision() || generation != command.expectedGeneration())
            return none(Decision.CONFLICT);
        // Both modes require exact mapped source, not source aliases; only explicit source mode makes a pointer write.
        if (!matchesExpectedSource(session, command, control)) return none(Decision.DENIED);
        Integer previousVersion = (Integer) control.get("desiredVersion");
        int highWater = control.getInteger("lastPublishedVersion");
        if (previousVersion != null && !publishedSnapshot(session, org, workflow, previousVersion, null))
            return none(Decision.UNAVAILABLE);

        Desired desired;
        Integer version = null;
        if (command.action() == Action.PUBLISH_APPROVED) {
            version = command.approvedVersion();
            // Only the exact already-materialized reviewed version, never historical repair or reuse.
            if (version <= highWater || !version.equals(control.get("approvedVersion"))
                    || !(control.get("approvedSnapshotId") instanceof String snapshotId)
                    || !canonical(snapshotId)
                    || !publishedSnapshot(session, org, workflow, version, snapshotId))
                return none(Decision.DENIED);
            desired = Desired.PUBLISHED;
        } else {
            if (previousVersion == null) return none(Decision.CONFLICT);
            desired = Desired.UNPUBLISHED;
        }

        if (source != null) {
            // Serialize actual source reads/writes and membership changes on the same guarded actor/org rows.
            source.fence.fenceMutation(session, List.of(ScopedSourceWriteFence.Scope.actor(source.actor.userId()),
                    ScopedSourceWriteFence.Scope.organization(org)));
            var sourceUpdate = collection(CollectionNames.WORKFLOW_DEFINITIONS).updateOne(session,
                    and(eq("_id", mappedId(workflow)), eq("organizationId", org),
                            eq("status", control.get("expectedSourceStatus")), eq("draftVersion", control.get("expectedSourceDraftVersion")),
                            eq("publishedVersion", control.get("expectedSourceVersion"))),
                    combine(set("status", desired == Desired.PUBLISHED ? "PUBLISHED" : "DRAFT"),
                            set("publishedVersion", version)));
            if (sourceUpdate.getModifiedCount() != 1) throw new IllegalStateException("Source pointer changed");
        }
        long authorityFence = authority.getLong("fence");
        // The future membership/revocation writer must serialize on this authority document.
        // Read before write, no mutation for denials; CAS here and control updates contend.
        var grantUpdate = collection(AUTHORITIES).updateOne(session, and(eq("_id", authorityId),
                eq("organizationId", org), eq("workflowId", workflow), eq("actorRef", actor),
                eq("state", "ACTIVE"), eq("revision", command.authorityRevision()), eq("fence", authorityFence)),
                inc("fence", 1L));
        if (grantUpdate.getModifiedCount() != 1) throw new IllegalStateException("Publication authority changed");

        long nextRevision = revision + 1, nextGeneration = generation + 1;
        var updates = new ArrayList<Bson>();
        updates.add(set("revision", nextRevision));
        updates.add(set("generation", nextGeneration));
        updates.add(set("desiredState", desired.name()));
        updates.add(set("desiredVersion", version));
        updates.add(set("lastPublishedVersion", version == null ? highWater : version));
        if (source != null) {
            updates.add(set("expectedSourceStatus", desired == Desired.PUBLISHED ? "PUBLISHED" : "DRAFT"));
            updates.add(set("expectedSourceVersion", version));
        }
        updates.add(set("approvedVersion", null));
        updates.add(set("approvedSnapshotId", null)); // consumed even on unpublish; fresh approval required
        if (collection(CONTROLS).updateOne(session, and(eq("_id", controlId), eq("organizationId", org),
                eq("workflowId", workflow), eq("state", "READY"), eq("revision", revision),
                eq("generation", generation)), combine(updates)).getModifiedCount() != 1)
            throw new IllegalStateException("Publication control changed");

        String eventId = UUID.randomUUID().toString();
        String intentId = identity.digest("publication-intent-v1", org, workflow, Long.toString(nextGeneration));
        Date time = Date.from(now);
        var result = new Document("desiredState", desired.name()).append("desiredVersion", version)
                .append("revision", nextRevision).append("generation", nextGeneration)
                .append("previousDesiredGeneration", generation).append("previousDesiredVersion", previousVersion);
        collection(OPERATIONS).insertOne(session, scope(operation, org, workflow)
                .append("actorRef", actor).append("fingerprint", fingerprint).append("digestVersion", 1)
                .append("eventId", eventId).append("intentId", intentId).append("acceptedAt", time)
                .append("result", result));
        collection(RECONCILIATION).insertOne(session, scope(intentId, org, workflow)
                .append("operationRef", operation).append("eventId", eventId)
                .append("desiredGeneration", nextGeneration).append("previousDesiredGeneration", generation)
                .append("previousDesiredVersion", previousVersion).append("desiredState", desired.name())
                .append("desiredVersion", version).append("status", "BLOCKED")
                .append("reason", "APPLIED_BINDING_UNVERIFIED").append("attempts", 0L)
                .append("createdAt", time)); // deliberately no dueAt, lease, external target, credential, callback
        collection(JOURNAL).insertOne(session, new Document("_id", eventId).append("eventId", eventId)
                .append("schemaVersion", 1).append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("organizationId", org).append("operationEventKey", identity.digest("publication-event-v1", operation))
                .append("operationId", eventId).append("correlationId", eventId).append("domain", "WORKFLOW")
                .append("action", eventAction()).append("source", "ADMIN")
                .append("producer", "publication-control").append("actorKind", "USER").append("actorRef", actor)
                .append("resourceType", "WORKFLOW_DEFINITION").append("resourceId", workflow)
                .append("workflowId", workflow).append("workflowVersion", version)
                .append("outcome", "ACCEPTED").append("metadata", new Document(result))
                .append("occurredAt", time).append("recordedAt", time));
        collection(DELIVERY).insertOne(session, new Document("_id", eventId).append("schemaVersion", 1)
                .append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("eventId", eventId).append("sinkId", "CANONICAL_PROJECTION")
                .append("status", "PENDING").append("dueAt", time).append("attempts", 0L).append("publisherFence", 0L));
        return new Outcome(Decision.ACCEPTED, nextRevision, nextGeneration, desired, version, eventId);
    }

    private Outcome replay(ClientSession session, Command command, String operation, String fingerprint, Document stored) {
        String org = command.organizationId(), workflow = command.workflowId();
        if (!isScoped(stored, operation, org, workflow) || !command.actorRef().equals(stored.get("actorRef"))
                || !Integer.valueOf(1).equals(stored.get("digestVersion"))
                || !(stored.get("fingerprint") instanceof String prior) || !prior.matches("[0-9a-f]{64}"))
            return none(Decision.DENIED);
        if (!fingerprint.equals(prior)) return none(Decision.CONFLICT);
        if (!(stored.get("result") instanceof Document result)
                || !(result.get("revision") instanceof Long revision) || revision < 2
                || !(result.get("generation") instanceof Long generation) || generation < 1
                || !(stored.get("eventId") instanceof String eventId) || !canonical(eventId)
                || !(stored.get("intentId") instanceof String intentId)
                || !intentId.equals(identity.digest("publication-intent-v1", org, workflow, Long.toString(generation)))
                || command.expectedRevision() == Long.MAX_VALUE || command.expectedGeneration() == Long.MAX_VALUE
                || revision != command.expectedRevision() + 1 || generation != command.expectedGeneration() + 1)
            return none(Decision.UNAVAILABLE);
        Desired desired = command.action() == Action.PUBLISH_APPROVED ? Desired.PUBLISHED : Desired.UNPUBLISHED;
        Integer version = command.approvedVersion();
        if (!sameResult(result, revision, generation, desired, version)
                || !Long.valueOf(generation - 1).equals(result.get("previousDesiredGeneration"))
                || !result.containsKey("previousDesiredVersion")
                || !(stored.get("acceptedAt") instanceof Date acceptedAt)) return none(Decision.UNAVAILABLE);
        Object previousVersion = result.get("previousDesiredVersion");
        if ((previousVersion != null && (!(previousVersion instanceof Integer p) || p < 1))
                || (desired == Desired.UNPUBLISHED && previousVersion == null)
                || (desired == Desired.PUBLISHED && previousVersion instanceof Integer priorPin && priorPin >= version))
            return none(Decision.UNAVAILABLE);
        // Replay is a scoped read: authority was checked and current source still exists. No
        // new publication or reconciliation even if the current shadow/source moved forward.
        if (sourceDefinition(session, org, workflow) == null) return none(Decision.DENIED);
        if (version != null && !publishedSnapshot(session, org, workflow, version, null)) return none(Decision.DENIED);
        Document intent = one(session, RECONCILIATION, intentId, org, workflow);
        Document event = collection(JOURNAL).find(session, and(eq("_id", eventId), eq("partitionScopeId", org))).first();
        Document delivery = collection(DELIVERY).find(session, and(eq("_id", eventId), eq("partitionScopeId", org))).first();
        if (!isScoped(intent, intentId, org, workflow) || !operation.equals(intent.get("operationRef"))
                || !eventId.equals(intent.get("eventId")) || !Long.valueOf(generation).equals(intent.get("desiredGeneration"))
                || !desired.name().equals(intent.get("desiredState")) || !intent.containsKey("desiredVersion")
                || !Objects.equals(version, intent.get("desiredVersion"))
                || !Long.valueOf(generation - 1).equals(intent.get("previousDesiredGeneration"))
                || !intent.containsKey("previousDesiredVersion")
                || !Objects.equals(previousVersion, intent.get("previousDesiredVersion"))
                || !acceptedAt.equals(intent.get("createdAt"))
                || !"BLOCKED".equals(intent.get("status")) || !"APPLIED_BINDING_UNVERIFIED".equals(intent.get("reason"))
                || !Long.valueOf(0L).equals(intent.get("attempts")) || intent.containsKey("dueAt")
                || intent.containsKey("leaseExpiresAt")
                || event == null || !eventId.equals(event.get("_id")) || !eventId.equals(event.get("eventId"))
                || !Integer.valueOf(1).equals(event.get("schemaVersion"))
                || !"VERIFIED_ORG".equals(event.get("partitionType")) || !org.equals(event.get("partitionScopeId"))
                || !org.equals(event.get("organizationId")) || !workflow.equals(event.get("workflowId"))
                || !workflow.equals(event.get("resourceId")) || !command.actorRef().equals(event.get("actorRef"))
                || !eventAction().equals(event.get("action")) || !"ACCEPTED".equals(event.get("outcome"))
                || !"WORKFLOW".equals(event.get("domain")) || !"ADMIN".equals(event.get("source"))
                || !"publication-control".equals(event.get("producer")) || !"USER".equals(event.get("actorKind"))
                || !"WORKFLOW_DEFINITION".equals(event.get("resourceType"))
                || !event.containsKey("workflowVersion") || !Objects.equals(version, event.get("workflowVersion"))
                || !eventId.equals(event.get("operationId")) || !eventId.equals(event.get("correlationId"))
                || !acceptedAt.equals(event.get("occurredAt")) || !acceptedAt.equals(event.get("recordedAt"))
                || !identity.digest("publication-event-v1", operation).equals(event.get("operationEventKey"))
                || !(event.get("metadata") instanceof Document metadata) || !result.equals(metadata)
                || delivery == null || !eventId.equals(delivery.get("_id")) || !eventId.equals(delivery.get("eventId"))
                || !Integer.valueOf(1).equals(delivery.get("schemaVersion"))
                || !"VERIFIED_ORG".equals(delivery.get("partitionType")) || !org.equals(delivery.get("partitionScopeId"))
                || !"CANONICAL_PROJECTION".equals(delivery.get("sinkId")))
            return none(Decision.UNAVAILABLE);
        if (source != null) source.fence.fenceAdmission(session, source.actor);
        return new Outcome(Decision.REPLAYED, revision, generation, desired, version, eventId);
    }

    private static boolean sameResult(Document result, long revision, long generation, Desired desired, Integer version) {
        return Long.valueOf(revision).equals(result.get("revision")) && Long.valueOf(generation).equals(result.get("generation"))
                && desired.name().equals(result.get("desiredState")) && result.containsKey("desiredVersion")
                && Objects.equals(version, result.get("desiredVersion"));
    }

    private boolean validAuthority(Document authority, Command cmd, String authorityId) {
        return isScoped(authority, authorityId, cmd.organizationId(), cmd.workflowId())
                && cmd.actorRef().equals(authority.get("actorRef")) && "ACTIVE".equals(authority.get("state"))
                && Long.valueOf(cmd.authorityRevision()).equals(authority.get("revision"))
                && cmd.authorityRevision() < Long.MAX_VALUE
                && Boolean.TRUE.equals(authority.get("canPublish"))
                && authority.get("fence") instanceof Long fence && fence >= 0 && fence < Long.MAX_VALUE;
    }

    private static boolean validControl(Document c, String id, String org, String workflow) {
        if (!isScoped(c, id, org, workflow) || !"READY".equals(c.get("state"))
                || !(c.get("revision") instanceof Long revision) || revision < 1 || revision == Long.MAX_VALUE
                || !(c.get("generation") instanceof Long generation) || generation < 0 || generation == Long.MAX_VALUE
                || !(c.get("lastPublishedVersion") instanceof Integer highWater) || highWater < 0
                || !(c.get("expectedSourceDraftVersion") instanceof Integer draft) || draft < 1
                || !c.containsKey("desiredVersion") || !c.containsKey("expectedSourceVersion")
                || !c.containsKey("approvedVersion") || !c.containsKey("approvedSnapshotId")) return false;
        Object sourceVersion = c.get("expectedSourceVersion");
        boolean source = ("DRAFT".equals(c.get("expectedSourceStatus")) && sourceVersion == null)
                || ("PUBLISHED".equals(c.get("expectedSourceStatus"))
                    && sourceVersion instanceof Integer v && v > 0 && v <= highWater);
        Object desiredVersion = c.get("desiredVersion");
        boolean desire = ("UNPUBLISHED".equals(c.get("desiredState")) && desiredVersion == null)
                || ("PUBLISHED".equals(c.get("desiredState"))
                    && desiredVersion instanceof Integer v && v > 0 && v.equals(highWater));
        Object approved = c.get("approvedVersion"), approvedId = c.get("approvedSnapshotId");
        boolean approval = (approved == null && approvedId == null)
                || (approved instanceof Integer v && v > highWater && approvedId instanceof String s && canonical(s));
        return source && desire && approval && "UNVERIFIED".equals(c.get("appliedBindingState"));
    }

    private boolean matchesExpectedSource(ClientSession session, Command cmd, Document control) {
        var def = sourceDefinition(session, cmd.organizationId(), cmd.workflowId());
        if (def == null || !control.get("expectedSourceStatus").equals(def.get("status"))
                || !control.get("expectedSourceDraftVersion").equals(def.get("draftVersion"))
                || !Objects.equals(control.get("expectedSourceVersion"), def.get("publishedVersion"))) return false;
        Integer sourcePin = (Integer) control.get("expectedSourceVersion");
        return sourcePin == null || publishedSnapshot(session, cmd.organizationId(), cmd.workflowId(), sourcePin, null);
    }

    private Document sourceDefinition(ClientSession session, String org, String workflow) {
        Object expected = mappedId(workflow);
        var filter = expected instanceof ObjectId ? or(eq("_id", expected), eq("_id", workflow)) : eq("_id", workflow);
        var rows = collection(CollectionNames.WORKFLOW_DEFINITIONS).find(session, and(filter, eq("organizationId", org)))
                .projection(include("_id", "organizationId", "status", "draftVersion", "publishedVersion"))
                .collation(BINARY).hintString("_id_").limit(2)
                .maxTime(queryTimeoutMs, TimeUnit.MILLISECONDS).into(new ArrayList<>());
        if (rows.size() != 1) return null;
        Document def = rows.getFirst();
        return expected.equals(def.get("_id")) && org.equals(def.get("organizationId")) ? def : null;
    }

    private boolean publishedSnapshot(ClientSession session, String org, String workflow, int version, String approvedSnapshotId) {
        var rows = collection(CollectionNames.WORKFLOW_VERSIONS)
                .find(session, and(eq("organizationId", org), eq("workflowDefinitionId", workflow), eq("version", version)))
                .projection(include("_id", "organizationId", "workflowDefinitionId", "version", "snapshotType"))
                .collation(BINARY).hintString(VERSION_INDEX).limit(2)
                .maxTime(queryTimeoutMs, TimeUnit.MILLISECONDS).into(new ArrayList<>());
        if (rows.size() != 1) return false;
        var s = rows.getFirst();
        Object actual = s.get("_id");
        boolean validId = actual instanceof ObjectId || (actual instanceof String id && canonical(id) && !ObjectId.isValid(id));
        return validId && (approvedSnapshotId == null || mappedId(approvedSnapshotId).equals(actual))
                && org.equals(s.get("organizationId")) && workflow.equals(s.get("workflowDefinitionId"))
                && Integer.valueOf(version).equals(s.get("version")) && "PUBLISHED".equals(s.get("snapshotType"));
    }

    private boolean versionIndexReady() {
        Document expected = MongoManualAdmissionAuthorization.versionKeys();
        int seen = 0, matching = 0;
        try (MongoCursor<Document> indexes = collection(CollectionNames.WORKFLOW_VERSIONS).listIndexes()
                .maxTime(queryTimeoutMs, TimeUnit.MILLISECONDS).iterator()) {
            while (indexes.hasNext()) {
                if (++seen > MAX_INDEXES) return false;
                Document index = indexes.next();
                if (!VERSION_INDEX.equals(index.get("name")) || !(index.get("key") instanceof Document keys)) continue;
                if (new ArrayList<>(expected.entrySet()).equals(new ArrayList<>(keys.entrySet()))
                        && Boolean.TRUE.equals(index.get("unique"))
                        && !index.containsKey("partialFilterExpression") && !index.containsKey("expireAfterSeconds")
                        && !Boolean.TRUE.equals(index.get("sparse")) && !Boolean.TRUE.equals(index.get("hidden"))
                        && (!index.containsKey("collation") || (index.get("collation") instanceof Document collation
                        && "simple".equals(collation.get("locale"))))) matching++;
            }
        }
        return matching == 1;
    }

    String controlKey(String org, String workflow) { return identity.digest("publication-control-v1", org, workflow); }
    String authorityKey(String org, String workflow, String actor) { return identity.digest("publication-authority-v1", org, workflow, actor); }

    /** Explicit verified-empty fixture helper only. No automatic bootstrapping. */
    void createSchemaForVerifiedEmptyFixture() {
        for (String name : List.of(CONTROLS, AUTHORITIES, OPERATIONS, RECONCILIATION, JOURNAL, DELIVERY))
            db.createCollection(name);
        IndexOptions unique = new IndexOptions().unique(true);
        collection(CONTROLS).createIndex(ascending("organizationId", "workflowId"), unique);
        collection(AUTHORITIES).createIndex(ascending("organizationId", "workflowId", "actorRef"), unique);
        collection(RECONCILIATION).createIndex(ascending("organizationId", "workflowId", "desiredGeneration"), unique);
        collection(JOURNAL).createIndex(ascending("partitionType", "partitionScopeId", "operationEventKey"), unique);
        collection(JOURNAL).createIndex(ascending("eventId"), unique);
        collection(DELIVERY).createIndex(ascending("partitionType", "partitionScopeId", "eventId", "sinkId"), unique);
    }

    private MongoCollection<Document> collection(String name) { return db.getCollection(name); }
    private Document one(ClientSession session, String name, String id, String org, String workflow) {
        return collection(name).find(session, and(eq("_id", id), eq("organizationId", org), eq("workflowId", workflow)))
                .collation(BINARY).hintString("_id_").maxTime(queryTimeoutMs, TimeUnit.MILLISECONDS).first();
    }
    private static Document scope(String id, String org, String workflow) {
        return new Document("_id", id).append("schemaVersion", 1).append("organizationId", org).append("workflowId", workflow);
    }
    private static boolean isScoped(Document row, String id, String org, String workflow) {
        return row != null && id.equals(row.get("_id")) && org.equals(row.get("organizationId"))
                && workflow.equals(row.get("workflowId")) && Integer.valueOf(1).equals(row.get("schemaVersion"));
    }
    private static Object mappedId(String id) { return ObjectId.isValid(id) ? new ObjectId(id) : id; }
    private static boolean canonical(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{1,128}")
                && (!ObjectId.isValid(id) || id.equals(new ObjectId(id).toHexString()));
    }
    private static void requireCanonical(String id) {
        if (!canonical(id)) throw new IllegalArgumentException("Invalid scoped identity");
    }
}
