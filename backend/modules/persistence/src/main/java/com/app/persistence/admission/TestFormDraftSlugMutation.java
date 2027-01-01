package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.app.common.model.form.FormSlugUtils;
import com.app.common.model.trigger.FormEnvironment;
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
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Projections.include;
import static com.mongodb.client.model.Updates.*;

/**
 * Actual coordinated mutation for an existing active FORM draft's TEST slug.
 * No graph replacement, publication, trigger synchronization, PROD registration
 * mutation, share issuance, route, Spring bean or startup provisioning.
 *
 * Explicit migration marker and READY actor/org fences are necessary, never
 * sufficient by themselves: all source writers must be drained and migrated,
 * and legacy source writes physically disabled before an operator certifies
 * this marker. No code here can create or promote a readiness marker.
 */
final class TestFormDraftSlugMutation {
    static final String SCHEMA_MARKER = "test-form-draft-slug-mutation-schema-v1";
    static final String CUTOVER_MARKER = "test-form-draft-slug-mutation-cutover-v1";
    static final String ENV_SLUG_INDEX = "env_slug";
    static final String WORKFLOW_ENV_INDEX = "workflow_env";
    private static final Collation BINARY = Collation.builder().locale("simple").build();
    private static final String JOURNAL = AcceptedRootPublication.JOURNAL;
    private static final String DELIVERY = AcceptedRootPublication.DELIVERY;
    private static final String ACTION = "TEST_FORM_DRAFT_SLUG_CHANGED";
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final SourceAuthorityPreparation source;
    private final ScopedSourceWriteFence fence;
    private final AdmissionHmac hmac;

    TestFormDraftSlugMutation(MongoClient client, String database, Clock trustedClock,
                              AdmissionTransactionRunner.Limits limits, byte[] stableKey) {
        db = Objects.requireNonNull(client).getDatabase(database)
                .withReadPreference(ReadPreference.primary()).withReadConcern(ReadConcern.MAJORITY)
                .withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        runner = new AdmissionTransactionRunner(client, trustedClock, limits);
        source = new SourceAuthorityPreparation(client, database);
        fence = new ScopedSourceWriteFence(client, database);
        hmac = new AdmissionHmac(stableKey);
    }

    /** Server-bound session context and stable server-issued operation ID. No arbitrary workflow graph. */
    record Command(SourceAuthorityPreparation.BoundContext context, String workflowId, String registrationId,
                   int expectedDraftVersion, Instant expectedRegistrationUpdatedAt, String newPublicSlug,
                   UUID operationId) {
        Command {
            Objects.requireNonNull(context);
            Objects.requireNonNull(operationId);
            if (!canonical(workflowId) || !canonicalUuid(registrationId)
                    || expectedDraftVersion < 1 || expectedDraftVersion == Integer.MAX_VALUE
                    || expectedRegistrationUpdatedAt == null
                    || expectedRegistrationUpdatedAt.getNano() % 1_000_000 != 0
                    || newPublicSlug == null || newPublicSlug.length() > 120
                    || !newPublicSlug.matches("[a-z0-9]+(?:-[a-z0-9]+)*"))
                throw new IllegalArgumentException("Invalid TEST draft mutation");
        }
        @Override public String toString() { return "TestDraftSlugCommand[redacted]"; }
    }

    enum Decision { ACCEPTED, REPLAYED, DENIED, CONFLICT, UNAVAILABLE, RECONCILIATION_REQUIRED }
    /** An immutable committed revision receipt, not a claim that the source still has that revision. */
    record Outcome(Decision decision, Integer sourceDraftVersion, Instant registrationUpdatedAt, String revisionEventId) {}
    private static Outcome none(Decision decision) { return new Outcome(decision, null, null, null); }

    Outcome change(Command command) {
        Objects.requireNonNull(command);
        try {
            requireUniqueIndex(CollectionNames.ORGANIZATION_MEMBERSHIPS, SourceAuthorityPreparation.MEMBER_INDEX,
                    new Document("userId", 1).append("organizationId", 1));
            requireUniqueIndex(CollectionNames.FORM_REGISTRATIONS, ENV_SLUG_INDEX,
                    new Document("environment", 1).append("slug", 1));
            requireUniqueIndex(CollectionNames.FORM_REGISTRATIONS, WORKFLOW_ENV_INDEX,
                    new Document("workflowDefinitionId", 1).append("environment", 1));
            requireUniqueIndex(JOURNAL, AcceptedRootPublication.EVENT_INDEX,
                    new Document("partitionType", 1).append("partitionScopeId", 1).append("operationEventKey", 1));
            requireUniqueIndex(JOURNAL, "eventId_1", new Document("eventId", 1));
            requireUniqueIndex(DELIVERY, AcceptedRootPublication.DELIVERY_INDEX,
                    new Document("partitionType", 1).append("partitionScopeId", 1).append("eventId", 1).append("sinkId", 1));
        } catch (RuntimeException unavailable) { return none(Decision.UNAVAILABLE); }
        String org = command.context().organization(), actor = command.context().actor().toHexString();
        String eventKey = hmac.digest("test-form-draft-slug-operation-v1", org, actor, command.operationId().toString());
        String fingerprint = hmac.digest("test-form-draft-slug-mutation-v1", org, actor, command.workflowId(),
                command.registrationId(), Integer.toString(command.expectedDraftVersion()),
                command.expectedRegistrationUpdatedAt().toString(), command.newPublicSlug());
        var result = runner.run((session, now) -> execute(session, now, command, eventKey, fingerprint));
        if (result instanceof AdmissionTransactionRunner.Committed<Outcome> committed) return committed.value();
        return none(result instanceof AdmissionTransactionRunner.Uncertain<?> ?
                Decision.RECONCILIATION_REQUIRED : Decision.UNAVAILABLE);
    }

    private Outcome execute(ClientSession session, Instant evaluatedAt, Command cmd, String key, String fingerprint) {
        var context = cmd.context();
        if (!source.hasCurrentOrganizationAdmin(session, context, evaluatedAt)) return none(Decision.DENIED);
        var schema = db.getCollection(AcceptedRootPublication.SCHEMA);
        require(schemaMarker().equals(schema.find(session, eq("_id", SCHEMA_MARKER)).first()));
        require(cutoverMarker().equals(schema.find(session, eq("_id", CUTOVER_MARKER)).first()));
        String org = context.organization(), actor = context.actor().toHexString();
        var journal = db.getCollection(JOURNAL);
        var prior = journal.find(session, and(eq("partitionType", "VERIFIED_ORG"),
                        eq("partitionScopeId", org), eq("operationEventKey", key)))
                .collation(BINARY).hintString(AcceptedRootPublication.EVENT_INDEX).limit(2)
                .maxTime(5, TimeUnit.SECONDS).into(new ArrayList<>());
        require(prior.size() <= 1);
        if (!prior.isEmpty()) {
            Document event = prior.getFirst();
            require(ACTION.equals(event.get("action")) && org.equals(event.get("organizationId"))
                    && actor.equals(event.get("actorRef")) && "ACCEPTED".equals(event.get("outcome")));
            if (!fingerprint.equals(event.get("operationFingerprint"))) return none(Decision.CONFLICT);
            require(cmd.workflowId().equals(event.get("resourceId"))
                    && cmd.registrationId().equals(event.get("registrationId"))
                    && Integer.valueOf(cmd.expectedDraftVersion()).equals(event.get("previousDraftVersion"))
                    && Integer.valueOf(cmd.expectedDraftVersion() + 1).equals(event.get("sourceDraftVersion"))
                    && event.get("registrationUpdatedAt") instanceof Date
                    && event.get("eventId") instanceof String eventId && canonicalUuid(eventId)
                    && eventId.equals(event.get("_id")));
            Document delivery = db.getCollection(DELIVERY).find(session, eq("_id", event.get("eventId"))).first();
            require(delivery != null && "VERIFIED_ORG".equals(delivery.get("partitionType"))
                    && org.equals(delivery.get("partitionScopeId")) && event.get("eventId").equals(delivery.get("eventId"))
                    && "CANONICAL_PROJECTION".equals(delivery.get("sinkId")));
            // Current membership must still be serialized; replay never applies
            // source mutations a second time or claims the receipt is current.
            fence.fenceAdmission(session, context.actor(), org);
            return new Outcome(Decision.REPLAYED, event.getInteger("sourceDraftVersion"),
                    event.getDate("registrationUpdatedAt").toInstant(), event.getString("eventId"));
        }

        Object expectedId = ObjectId.isValid(cmd.workflowId()) ? new ObjectId(cmd.workflowId()) : cmd.workflowId();
        var drafts = db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS)
                .find(session, or(eq("_id", expectedId), eq("_id", cmd.workflowId())))
                .projection(include("_id", "organizationId", "status", "draftVersion", "publishedVersion",
                        "hasUnpublishedChanges", "updatedAt", "trigger"))
                .collation(BINARY).hintString("_id_").limit(2).maxTime(5, TimeUnit.SECONDS).into(new ArrayList<>());
        if (drafts.size() != 1 || !expectedId.equals(drafts.getFirst().get("_id"))
                || !org.equals(drafts.getFirst().get("organizationId"))) return none(Decision.DENIED);
        Document draft = drafts.getFirst();
        Document registration = db.getCollection(CollectionNames.FORM_REGISTRATIONS)
                .find(session, eq("_id", cmd.registrationId()))
                .projection(include("_id", "environment", "organizationId", "workflowDefinitionId",
                        "slug", "active", "sourceDraftVersion", "updatedAt"))
                .collation(BINARY).hintString("_id_").maxTime(5, TimeUnit.SECONDS).first();
        if (registration == null || !cmd.registrationId().equals(registration.get("_id"))
                || !org.equals(registration.get("organizationId"))
                || !cmd.workflowId().equals(registration.get("workflowDefinitionId"))
                || !"TEST".equals(registration.get("environment")) || !Boolean.TRUE.equals(registration.get("active")))
            return none(Decision.DENIED);

        Date priorRegistrationTime = Date.from(cmd.expectedRegistrationUpdatedAt());
        String status = draft.getString("status");
        Object publishedVersion = draft.get("publishedVersion");
        if (!(("DRAFT".equals(status) && publishedVersion == null)
                || ("PUBLISHED".equals(status) && publishedVersion instanceof Integer v && v > 0))
                || !Integer.valueOf(cmd.expectedDraftVersion()).equals(draft.get("draftVersion"))
                || !Integer.valueOf(cmd.expectedDraftVersion()).equals(registration.get("sourceDraftVersion"))
                || !priorRegistrationTime.equals(registration.get("updatedAt"))
                || !(draft.get("updatedAt") instanceof Date draftUpdatedAt)
                || !(draft.get("trigger") instanceof Document trigger) || !"FORM".equals(trigger.get("type"))
                || !(trigger.get("form") instanceof Document form) || !Boolean.TRUE.equals(form.get("active"))
                || !(form.get("slug") instanceof String priorPublicSlug)
                || priorPublicSlug.length() > 120 || !priorPublicSlug.matches("[a-z0-9]+(?:-[a-z0-9]+)*")
                || !FormSlugUtils.registrationSlug(priorPublicSlug, FormEnvironment.TEST).equals(registration.get("slug")))
            return none(Decision.CONFLICT);
        String priorSlug = registration.getString("slug");
        String newSlug = FormSlugUtils.registrationSlug(cmd.newPublicSlug(), FormEnvironment.TEST);
        if (newSlug.equals(priorSlug)) return none(Decision.CONFLICT);
        Instant revisionTime = evaluatedAt.truncatedTo(ChronoUnit.MILLIS);
        Date time = Date.from(revisionTime);
        // No same-millisecond or clock-reversal registration revision.
        require(time.after(priorRegistrationTime) && time.after(draftUpdatedAt));

        // Do not expose another tenant's registration. Both unique indexes are
        // required; a cross-organization collision after this read aborts both writes.
        if (db.getCollection(CollectionNames.FORM_REGISTRATIONS)
                .find(session, and(eq("environment", "TEST"), eq("slug", newSlug)))
                .collation(BINARY).hintString(ENV_SLUG_INDEX).limit(1).maxTime(5, TimeUnit.SECONDS).first() != null)
            return none(Decision.CONFLICT);
        var exactRegistration = db.getCollection(CollectionNames.FORM_REGISTRATIONS)
                .find(session, and(eq("workflowDefinitionId", cmd.workflowId()), eq("environment", "TEST")))
                .projection(include("_id")).collation(BINARY).hintString(WORKFLOW_ENV_INDEX).limit(2)
                .maxTime(5, TimeUnit.SECONDS).into(new ArrayList<>());
        require(exactRegistration.size() == 1 && cmd.registrationId().equals(exactRegistration.getFirst().get("_id")));

        // Source mutation AND canonical immutable revision journal/delivery must
        // commit in one transaction. The shared mutation fence increments both
        // actor/org authority revisions, invalidating prior source authority.
        fence.fenceMutation(session, List.of(ScopedSourceWriteFence.Scope.actor(context.actor()),
                ScopedSourceWriteFence.Scope.organization(org)));
        int nextVersion = cmd.expectedDraftVersion() + 1;
        require(db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS).updateOne(session,
                and(eq("_id", expectedId), eq("organizationId", org), eq("status", status),
                        eq("publishedVersion", publishedVersion), eq("draftVersion", cmd.expectedDraftVersion()),
                        eq("updatedAt", draftUpdatedAt), eq("trigger.type", "FORM"),
                        eq("trigger.form.active", true), eq("trigger.form.slug", priorPublicSlug)),
                combine(set("trigger.form.slug", cmd.newPublicSlug()), set("draftVersion", nextVersion),
                        set("hasUnpublishedChanges", true), set("updatedAt", time), set("lastModifiedBy", actor)))
                .getModifiedCount() == 1);
        require(db.getCollection(CollectionNames.FORM_REGISTRATIONS).updateOne(session,
                and(eq("_id", cmd.registrationId()), eq("environment", "TEST"), eq("active", true),
                        eq("organizationId", org), eq("workflowDefinitionId", cmd.workflowId()), eq("slug", priorSlug),
                        eq("sourceDraftVersion", cmd.expectedDraftVersion()), eq("updatedAt", priorRegistrationTime)),
                combine(set("slug", newSlug), set("sourceDraftVersion", nextVersion), set("updatedAt", time)))
                .getModifiedCount() == 1);

        String event = UUID.randomUUID().toString();
        // Immutable metadata-only revision receipt: raw slug, graph, session
        // signing secret, user email and bearer credentials never enter audit.
        journal.insertOne(session, new Document("_id", event).append("eventId", event)
                .append("schemaVersion", 1).append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("organizationId", org).append("operationEventKey", key).append("operationFingerprint", fingerprint)
                .append("operationId", event).append("correlationId", event).append("domain", "WORKFLOW")
                .append("action", ACTION).append("source", "STUDIO").append("producer", "test-form-source-writer")
                .append("actorKind", "USER").append("actorRef", actor).append("resourceType", "WORKFLOW_DEFINITION")
                .append("resourceId", cmd.workflowId()).append("registrationId", cmd.registrationId())
                .append("previousDraftVersion", cmd.expectedDraftVersion()).append("sourceDraftVersion", nextVersion)
                .append("registrationUpdatedAt", time).append("outcome", "ACCEPTED")
                .append("occurredAt", time).append("recordedAt", time));
        db.getCollection(DELIVERY).insertOne(session, new Document("_id", event).append("schemaVersion", 1)
                .append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("eventId", event).append("sinkId", "CANONICAL_PROJECTION").append("status", "PENDING")
                .append("dueAt", time).append("attempts", 0L).append("publisherFence", 0L));
        return new Outcome(Decision.ACCEPTED, nextVersion, revisionTime, event);
    }

    static Document schemaMarker() {
        return new Document("_id", SCHEMA_MARKER).append("state", "PREPARATION_SCHEMA").append("protocol", 1)
                .append("registrationCollection", CollectionNames.FORM_REGISTRATIONS)
                .append("envSlugIndex", ENV_SLUG_INDEX).append("workflowEnvIndex", WORKFLOW_ENV_INDEX)
                .append("journal", JOURNAL).append("journalIdentityIndex", AcceptedRootPublication.EVENT_INDEX)
                .append("journalEventIndex", "eventId_1").append("delivery", DELIVERY)
                .append("deliveryIdentityIndex", AcceptedRootPublication.DELIVERY_INDEX);
    }

    /** Expected external migration certification only. No production provisioning method. */
    private static Document cutoverMarker() {
        return new Document("_id", CUTOVER_MARKER).append("state", "READY").append("protocol", 1)
                .append("legacySourceWritesDisabled", true).append("legacyWritersDrained", true)
                .append("allAffectedWritersCoordinated", true);
    }

    private void requireUniqueIndex(String collection, String name, Document keys) {
        int seen = 0, matching = 0;
        try (var cursor = db.getCollection(collection).listIndexes().maxTime(5, TimeUnit.SECONDS).iterator()) {
            while (cursor.hasNext()) {
                Document index = cursor.next();
                require(++seen <= 64);
                if (!name.equals(index.get("name"))) continue;
                require(index.get("key") instanceof Document existing
                        && new ArrayList<>(keys.entrySet()).equals(new ArrayList<>(existing.entrySet()))
                        && Boolean.TRUE.equals(index.get("unique")) && !Boolean.TRUE.equals(index.get("sparse"))
                        && !Boolean.TRUE.equals(index.get("hidden")) && !index.containsKey("partialFilterExpression")
                        && !index.containsKey("expireAfterSeconds")
                        && (!index.containsKey("collation") || (index.get("collation") instanceof Document collation
                            && "simple".equals(collation.get("locale")))));
                matching++;
            }
        }
        require(matching == 1);
    }
    private static boolean canonical(String value) {
        return value != null && value.matches("[A-Za-z0-9_-]{1,128}")
                && (!ObjectId.isValid(value) || value.equals(new ObjectId(value).toHexString()));
    }
    private static boolean canonicalUuid(String value) {
        if (value == null || value.length() != 36) return false;
        try { return UUID.fromString(value).toString().equals(value); }
        catch (IllegalArgumentException invalid) { return false; }
    }
    private static void require(boolean condition) {
        if (!condition) throw new ScopedSourceWriteFence.NotReady();
    }
}
