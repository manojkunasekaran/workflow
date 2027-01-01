package com.app.persistence.admission;

import com.app.common.auth.OrganizationRole;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Projections.include;
import static com.mongodb.client.model.Updates.set;

/**
 * Coordinated existing-organization membership role change/removal.
 * No bean, controller, invitation, global account mutation, automatic session
 * logout, grant provisioning, READY promotion or legacy fallback.
 *
 * Explicit external cutover certification is necessary because the other
 * authority writers still need shared actor/organization coordination.
 */
final class OrganizationMembershipMutation {
    static final String SCHEMA_MARKER = "organization-membership-mutation-schema-v1";
    static final String CUTOVER_MARKER = "organization-membership-mutation-cutover-v1";
    private static final Collation BINARY = Collation.builder().locale("simple").build();
    private static final String JOURNAL = AcceptedRootPublication.JOURNAL;
    private static final String DELIVERY = AcceptedRootPublication.DELIVERY;
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final SourceAuthorityPreparation source;
    private final ScopedSourceWriteFence fence;
    private final AdmissionHmac hmac;

    OrganizationMembershipMutation(MongoClient client, String database, Clock clock,
                                   AdmissionTransactionRunner.Limits limits, byte[] stableKey) {
        db = Objects.requireNonNull(client).getDatabase(database)
                .withReadPreference(ReadPreference.primary()).withReadConcern(ReadConcern.MAJORITY)
                .withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        runner = new AdmissionTransactionRunner(client, clock, limits);
        source = new SourceAuthorityPreparation(client, database);
        fence = new ScopedSourceWriteFence(client, database);
        hmac = new AdmissionHmac(stableKey);
    }

    enum Operation {
        ROLE_CHANGE("ORGANIZATION_MEMBER_ROLE_CHANGED"), REVOKE("ORGANIZATION_MEMBER_REVOKED");
        private final String eventAction;
        Operation(String eventAction) { this.eventAction = eventAction; }
    }

    /** Authenticated context and stable server-issued operation ID. Target user derived from the stored membership. */
    record Command(SourceAuthorityPreparation.BoundContext context, ObjectId membershipId,
                   OrganizationRole expectedRole, Operation operation, OrganizationRole newRole, UUID operationId) {
        Command {
            Objects.requireNonNull(context);
            Objects.requireNonNull(membershipId);
            Objects.requireNonNull(expectedRole);
            Objects.requireNonNull(operation);
            Objects.requireNonNull(operationId);
            if ((operation == Operation.ROLE_CHANGE && (newRole == null || newRole == expectedRole))
                    || (operation == Operation.REVOKE && newRole != null))
                throw new IllegalArgumentException("Invalid membership mutation");
        }
        @Override public String toString() { return "MembershipMutationCommand[redacted]"; }
    }

    enum Decision { ACCEPTED, REPLAYED, DENIED, CONFLICT, UNAVAILABLE, RECONCILIATION_REQUIRED }
    /** Immutable accepted operation receipt; never a claim that the role is still current. */
    record Outcome(Decision decision, String eventId) {}
    private static Outcome none(Decision decision) { return new Outcome(decision, null); }

    Outcome mutate(Command command) {
        Objects.requireNonNull(command);
        try {
            requireUniqueIndex(CollectionNames.ORGANIZATION_MEMBERSHIPS, SourceAuthorityPreparation.MEMBER_INDEX,
                    new Document("userId", 1).append("organizationId", 1));
            requireUniqueIndex(JOURNAL, AcceptedRootPublication.EVENT_INDEX,
                    new Document("partitionType", 1).append("partitionScopeId", 1).append("operationEventKey", 1));
            requireUniqueIndex(JOURNAL, "eventId_1", new Document("eventId", 1));
            requireUniqueIndex(DELIVERY, AcceptedRootPublication.DELIVERY_INDEX,
                    new Document("partitionType", 1).append("partitionScopeId", 1).append("eventId", 1).append("sinkId", 1));
        } catch (RuntimeException unavailable) { return none(Decision.UNAVAILABLE); }

        String org = command.context().organization(), actor = command.context().actor().toHexString();
        String eventKey = hmac.digest("organization-member-operation-v1", org, actor, command.operationId().toString());
        String fingerprint = hmac.digest("organization-member-mutation-v1", org, actor,
                command.membershipId().toHexString(), command.expectedRole().name(),
                command.operation().name(), command.newRole() == null ? "ABSENT" : command.newRole().name());
        var result = runner.run((session, now) -> execute(session, now, command, eventKey, fingerprint));
        if (result instanceof AdmissionTransactionRunner.Committed<Outcome> committed) return committed.value();
        return none(result instanceof AdmissionTransactionRunner.Uncertain<?> ?
                Decision.RECONCILIATION_REQUIRED : Decision.UNAVAILABLE);
    }

    private Outcome execute(ClientSession session, Instant now, Command cmd, String key, String fingerprint) {
        var context = cmd.context();
        if (!source.hasCurrentOrganizationAdmin(session, context, now)) return none(Decision.DENIED);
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
            require(org.equals(event.get("organizationId")) && actor.equals(event.get("actorRef"))
                    && "ACCEPTED".equals(event.get("outcome"))
                    && "ORGANIZATION_MEMBERSHIP".equals(event.get("resourceType")));
            if (!fingerprint.equals(event.get("operationFingerprint"))) return none(Decision.CONFLICT);
            require(cmd.operation().eventAction.equals(event.get("action"))
                    && cmd.membershipId().toHexString().equals(event.get("resourceId"))
                    && cmd.expectedRole().name().equals(event.get("previousRole"))
                    && (cmd.operation() == Operation.REVOKE ? !event.containsKey("newRole")
                        : cmd.newRole().name().equals(event.get("newRole")))
                    && event.get("targetActorRef") instanceof String target && ObjectId.isValid(target)
                    && !actor.equals(target) && event.get("eventId") instanceof String eventId
                    && canonicalUuid(eventId) && eventId.equals(event.get("_id")));
            Document projection = db.getCollection(DELIVERY).find(session, eq("_id", event.get("eventId"))).first();
            require(projection != null && "VERIFIED_ORG".equals(projection.get("partitionType"))
                    && org.equals(projection.get("partitionScopeId")) && event.get("eventId").equals(projection.get("eventId"))
                    && "CANONICAL_PROJECTION".equals(projection.get("sinkId")));
            // Current actor authorization is serialized; never mutate target
            // role or target authority revision a second time on replay.
            fence.fenceAdmission(session, context.actor(), org);
            return new Outcome(Decision.REPLAYED, event.getString("eventId"));
        }

        var memberships = db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS);
        var rows = memberships.find(session, or(eq("_id", cmd.membershipId()), eq("_id", cmd.membershipId().toHexString())))
                .projection(include("_id", "userId", "organizationId", "role"))
                .collation(BINARY).hintString("_id_").limit(2).maxTime(5, TimeUnit.SECONDS).into(new ArrayList<>());
        if (rows.size() != 1 || !cmd.membershipId().equals(rows.getFirst().get("_id"))
                || !org.equals(rows.getFirst().get("organizationId"))
                || !(rows.getFirst().get("userId") instanceof ObjectId targetActor)) return none(Decision.DENIED);
        Document membership = rows.getFirst();

        // Self mutation is forbidden. Since the requester was independently
        // verified as an explicit current ORGANIZATION_ADMIN, the distinct
        // affected actor cannot be the last surviving admin. The shared actor
        // and org guard serializes this proof against concurrent demotion or
        // removal of the requester; no unbounded member count is needed.
        if (targetActor.equals(context.actor())) return none(Decision.DENIED);
        if (!cmd.expectedRole().name().equals(membership.get("role"))) return none(Decision.CONFLICT);
        var exact = memberships.find(session, and(eq("userId", targetActor), eq("organizationId", org)))
                .projection(include("_id", "role", "userId", "organizationId"))
                .collation(BINARY).hintString(SourceAuthorityPreparation.MEMBER_INDEX).limit(2)
                .maxTime(5, TimeUnit.SECONDS).into(new ArrayList<>());
        require(exact.size() == 1 && membership.equals(exact.getFirst()));
        // Do not grant a role to an absent/legacy/unverified account. Explicit
        // membership revocation may clean up an orphan, but still requires the
        // affected actor's existing READY guard and cannot create one.
        if (cmd.operation() == Operation.ROLE_CHANGE) {
            var accounts = db.getCollection(CollectionNames.USER_ACCOUNTS)
                    .find(session, or(eq("_id", targetActor), eq("_id", targetActor.toHexString())))
                    .projection(include("_id", "signInMethod", "platformAdmin"))
                    .collation(BINARY).hintString("_id_").limit(2).maxTime(5, TimeUnit.SECONDS).into(new ArrayList<>());
            if (accounts.size() != 1 || !targetActor.equals(accounts.getFirst().get("_id"))
                    || !"OAUTH".equals(accounts.getFirst().get("signInMethod"))
                    || !Boolean.FALSE.equals(accounts.getFirst().get("platformAdmin"))) return none(Decision.DENIED);
        }

        // Three verified authorities, deterministically ordered by the shared
        // gate. All admission/policy readers that concern this affected actor
        // must use the same guard protocol; no stale grant may be retained.
        fence.fenceMutation(session, List.of(ScopedSourceWriteFence.Scope.actor(context.actor()),
                ScopedSourceWriteFence.Scope.actor(targetActor), ScopedSourceWriteFence.Scope.organization(org)));
        var expected = and(eq("_id", cmd.membershipId()), eq("userId", targetActor),
                eq("organizationId", org), eq("role", cmd.expectedRole().name()));
        if (cmd.operation() == Operation.REVOKE) {
            require(memberships.deleteOne(session, expected).getDeletedCount() == 1);
        } else {
            require(memberships.updateOne(session, expected, set("role", cmd.newRole().name())).getModifiedCount() == 1);
        }

        String event = UUID.randomUUID().toString();
        Date time = Date.from(now);
        Document revision = new Document("_id", event).append("eventId", event)
                .append("schemaVersion", 1).append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("organizationId", org).append("operationEventKey", key).append("operationFingerprint", fingerprint)
                .append("operationId", event).append("correlationId", event).append("domain", "POLICY")
                .append("action", cmd.operation().eventAction).append("source", "ADMIN").append("producer", "membership-source-writer")
                .append("actorKind", "USER").append("actorRef", actor).append("resourceType", "ORGANIZATION_MEMBERSHIP")
                .append("resourceId", cmd.membershipId().toHexString()).append("targetActorRef", targetActor.toHexString())
                .append("previousRole", cmd.expectedRole().name()).append("outcome", "ACCEPTED")
                .append("occurredAt", time).append("recordedAt", time);
        if (cmd.operation() == Operation.ROLE_CHANGE) revision.append("newRole", cmd.newRole().name());
        // Metadata-only immutable accepted mutation: no email, display name,
        // auth session hash/token, raw request body or bearer capability.
        journal.insertOne(session, revision);
        db.getCollection(DELIVERY).insertOne(session, new Document("_id", event).append("schemaVersion", 1)
                .append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("eventId", event).append("sinkId", "CANONICAL_PROJECTION").append("status", "PENDING")
                .append("dueAt", time).append("attempts", 0L).append("publisherFence", 0L));
        return new Outcome(Decision.ACCEPTED, event);
    }

    static Document schemaMarker() {
        return new Document("_id", SCHEMA_MARKER).append("state", "PREPARATION_SCHEMA").append("protocol", 1)
                .append("membershipCollection", CollectionNames.ORGANIZATION_MEMBERSHIPS)
                .append("membershipIdentityIndex", SourceAuthorityPreparation.MEMBER_INDEX)
                .append("journal", JOURNAL).append("journalIdentityIndex", AcceptedRootPublication.EVENT_INDEX)
                .append("journalEventIndex", "eventId_1").append("delivery", DELIVERY)
                .append("deliveryIdentityIndex", AcceptedRootPublication.DELIVERY_INDEX);
    }

    /** Required external migration certificate, never provisioned by this class. */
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

    private static boolean canonicalUuid(String value) {
        if (value == null || value.length() != 36) return false;
        try { return UUID.fromString(value).toString().equals(value); }
        catch (IllegalArgumentException invalid) { return false; }
    }
    private static void require(boolean condition) {
        if (!condition) throw new ScopedSourceWriteFence.NotReady();
    }
}
