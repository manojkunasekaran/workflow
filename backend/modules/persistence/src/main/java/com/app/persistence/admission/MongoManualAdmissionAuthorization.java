package com.app.persistence.admission;

import com.app.common.auth.OrganizationRole;
import com.app.common.auth.SignInMethod;
import com.app.common.constant.CollectionNames;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Collation;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Projections.include;

/**
 * Dormant manual production admission source adapter. Reads real mapped source fields in the
 * admission session, never authenticates a browser/session itself, no active bean or route.
 * Requires a separately provisioned and verified schema with coordinated DDL freeze.
 */
public final class MongoManualAdmissionAuthorization implements ManualAdmissionStore.Authorization {
    static final String MEMBER_INDEX = "manual_admission_member_org_unique";
    static final String VERSION_INDEX = "org_workflow_version_unique";
    private static final Collation BINARY = Collation.builder().locale("simple").build();
    private static final int MAX_INDEXES = 64;
    private final MongoDatabase db;
    private final VerifiedActor actor;
    private final long queryTimeoutMs;

    private MongoManualAdmissionAuthorization(MongoDatabase db, VerifiedActor actor,long queryTimeoutMs) {
        this.db = db;
        this.actor = actor;
        this.queryTimeoutMs = queryTimeoutMs;
    }

    /** Bound to verified server ingress, never a request DTO or substitute for authentication. */
    public record VerifiedActor(ObjectId userId,String organizationId) {
        public VerifiedActor {
            Objects.requireNonNull(userId);
            if (!opaque(organizationId) || !canonical(organizationId))
                throw new IllegalArgumentException("Invalid verified organization");
        }
        @Override public String toString() { return "VerifiedManualActor[redacted]"; }
    }

    /**
     * Read-only readiness inspection, prior to creating a store with this adapter (same client/db).
     * No automatic index/membership creation. Keep DDL frozen while using the adapter.
     */
    public static Optional<MongoManualAdmissionAuthorization> openVerified(
            MongoClient client,String database,VerifiedActor actor,Duration queryTimeout) {
        Objects.requireNonNull(client);
        Objects.requireNonNull(actor);
        long millis = Objects.requireNonNull(queryTimeout).toMillis();
        if (millis < 1) throw new IllegalArgumentException("Positive query budget required");
        var db = client.getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY);
        var candidate = new MongoManualAdmissionAuthorization(db,actor,millis);
        try {
            return indexReady(db,millis,CollectionNames.ORGANIZATION_MEMBERSHIPS,MEMBER_INDEX,memberKeys())
                    && versionIndexReady(db,millis)
                    ? Optional.of(candidate) : Optional.empty();
        } catch (RuntimeException invalidOrUnavailable) {
            return Optional.empty();
        }
    }

    @Override
    public ManualAdmissionStore.Pin resolveNew(ClientSession session,ManualAdmissionStore.Command command) {
        if (!isBound(command) || !hasMembership(session)) return null;
        Document definition = definition(session,command.workflowId());
        if (definition == null || !WorkflowStatus.PUBLISHED.name().equals(definition.get("status"))
                || !(definition.get("publishedVersion") instanceof Integer version) || version < 1
                || (command.requestedVersion() != null && !command.requestedVersion().equals(version))) return null;
        if (!publishedSnapshot(session,command.workflowId(),version)) return null;
        return new ManualAdmissionStore.Pin(command.workflowId(),version);
    }

    @Override
    public boolean canReadExisting(ClientSession session,ManualAdmissionStore.Command command,String rootId,
                                   ManualAdmissionStore.Pin pin) {
        if (!isBound(command) || !hasMembership(session) || !opaque(rootId) || pin == null
                || !command.workflowId().equals(pin.workflowDefinitionId())) return false;
        // Historical replay does not resolve today's published pointer. The scoped definition
        // must still exist, and the immutable historical PUBLISHED snapshot must remain verifiable.
        if (definition(session,command.workflowId()) == null
                || !publishedSnapshot(session,pin.workflowDefinitionId(),pin.version())) return false;
        Document root = db.getCollection(CollectionNames.WORKFLOW_EXECUTIONS).find(session,
                        and(eq("_id",rootId),eq("organizationId",actor.organizationId())))
                .projection(include("_id","organizationId","workflowId","workflowDefinitionId","workflowVersion",
                        "executionType","triggeredBy","createdBy","pool","admissionId","targetTaskId"))
                .collation(BINARY).hintString("_id_").maxTime(queryTimeoutMs,TimeUnit.MILLISECONDS).first();
        return root != null && rootId.equals(root.get("_id")) && actor.organizationId().equals(root.get("organizationId"))
                && command.workflowId().equals(root.get("workflowId"))
                && pin.workflowDefinitionId().equals(root.get("workflowDefinitionId"))
                && Integer.valueOf(pin.version()).equals(root.get("workflowVersion"))
                && command.actorRef().equals(root.get("createdBy"))
                && "ASYNC".equals(root.get("executionType")) && "MANUAL".equals(root.get("triggeredBy"))
                && "PRODUCTION".equals(root.get("pool")) && root.get("targetTaskId") == null
                && root.get("admissionId") instanceof String admissionId && admissionId.matches("[0-9a-f]{64}");
    }

    private boolean isBound(ManualAdmissionStore.Command command) {
        return command != null && actor.userId().toHexString().equals(command.actorRef())
                && actor.organizationId().equals(command.organizationId())
                && canonical(command.workflowId());
    }

    private boolean hasMembership(ClientSession session) { return hasMembership(session, false); }

    boolean canAdministerPublication(ClientSession session, String org, String actorRef) {
        return actor.organizationId().equals(org) && actor.userId().toHexString().equals(actorRef)
                && hasMembership(session, true);
    }

    private boolean hasMembership(ClientSession session, boolean adminOnly) {
        // Existing account + actual tenant membership, never global platformAdmin fallback.
        // DEMO and unknown sign-in methods are outside this dormant production-pool slice.
        String actorHex = actor.userId().toHexString();
        var account = oneMappedId(session,CollectionNames.USER_ACCOUNTS,actorHex,null,"_id","signInMethod");
        if (account == null || !actor.userId().equals(account.get("_id"))
                || !SignInMethod.OAUTH.name().equals(account.get("signInMethod"))) return false;
        String org = actor.organizationId();
        if (oneMappedId(session,CollectionNames.ORGANIZATIONS,org,null,"_id") == null) return false;
        var memberships = db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).find(session,
                        and(eq("userId",actor.userId()),eq("organizationId",org)))
                .projection(include("_id","userId","organizationId","role"))
                .collation(BINARY).hintString(MEMBER_INDEX).limit(2)
                .maxTime(queryTimeoutMs,TimeUnit.MILLISECONDS).into(new ArrayList<>());
        if (memberships.size() != 1) return false;
        Document member = memberships.getFirst();
        Object role = member.get("role");
        return member.get("_id") instanceof ObjectId && actor.userId().equals(member.get("userId"))
                && org.equals(member.get("organizationId"))
                && ((!adminOnly && OrganizationRole.MEMBER.name().equals(role)) || OrganizationRole.ORGANIZATION_ADMIN.name().equals(role));
    }

    private Document definition(ClientSession session,String id) {
        Document row = oneMappedId(session,CollectionNames.WORKFLOW_DEFINITIONS,id,actor.organizationId(),
                "_id","organizationId","status","publishedVersion");
        if (row == null) return null;
        Object status = row.get("status");
        Object pointer = row.get("publishedVersion");
        if (WorkflowStatus.DRAFT.name().equals(status) && pointer == null) return row;
        if (WorkflowStatus.PUBLISHED.name().equals(status) && pointer instanceof Integer version && version > 0) return row;
        return null;
    }

    /** Spring @Id String stores valid hex ObjectIds as ObjectId; current UUIDs as strings. */
    private Document oneMappedId(ClientSession session,String collection,String id,String org,String... metadataFields) {
        if (!opaque(id) || !canonical(id)) return null;
        Object expected = ObjectId.isValid(id) ? new ObjectId(id) : id;
        // Both possible persisted aliases are exact _id points. A string alias for a canonical
        // ObjectId cannot silently replace the Spring mapping; ambiguity always denies.
        Bson filter = expected instanceof ObjectId ? or(eq("_id",expected),eq("_id",id)) : eq("_id",id);
        if (org != null) filter = and(filter,eq("organizationId",org));
        var rows = db.getCollection(collection).find(session,filter).projection(include(metadataFields))
                .collation(BINARY).hintString("_id_").limit(2).maxTime(queryTimeoutMs,TimeUnit.MILLISECONDS)
                .into(new ArrayList<>());
        if (rows.size() != 1) return null;
        Document row = rows.getFirst();
        return expected.equals(row.get("_id")) && (org == null || org.equals(row.get("organizationId"))) ? row : null;
    }

    private boolean publishedSnapshot(ClientSession session,String definitionId,int version) {
        if (version < 1) return false;
        String org = actor.organizationId();
        var snapshots = db.getCollection(CollectionNames.WORKFLOW_VERSIONS).find(session,
                        and(eq("organizationId",org),eq("workflowDefinitionId",definitionId),eq("version",version)))
                .projection(include("_id","organizationId","workflowDefinitionId","version","snapshotType"))
                .collation(BINARY).hintString(VERSION_INDEX).limit(2).maxTime(queryTimeoutMs,TimeUnit.MILLISECONDS)
                .into(new ArrayList<>());
        if (snapshots.size() != 1) return false;
        Document row = snapshots.getFirst();
        Object id = row.get("_id");
        return (id instanceof ObjectId || (id instanceof String stringId && opaque(stringId) && !ObjectId.isValid(stringId)))
                && org.equals(row.get("organizationId")) && definitionId.equals(row.get("workflowDefinitionId"))
                && Integer.valueOf(version).equals(row.get("version"))
                && WorkflowVersionSnapshotType.PUBLISHED.name().equals(row.get("snapshotType"));
    }

    static Document memberKeys() { return new Document("userId",1).append("organizationId",1); }
    static Document versionKeys() { return new Document("organizationId",1).append("workflowDefinitionId",1).append("version",1); }

    static boolean versionIndexReady(MongoDatabase db,long queryTimeoutMs) {
        return indexReady(db,queryTimeoutMs,CollectionNames.WORKFLOW_VERSIONS,VERSION_INDEX,versionKeys());
    }

    private static boolean indexReady(MongoDatabase db,long queryTimeoutMs,String collection,String name,Document expected) {
        int seen = 0;
        int matching = 0;
        try (MongoCursor<Document> indexes = db.getCollection(collection).listIndexes()
                .maxTime(queryTimeoutMs,TimeUnit.MILLISECONDS).iterator()) {
            while (indexes.hasNext()) {
                if (++seen > MAX_INDEXES) return false;
                Document index = indexes.next();
                if (!name.equals(index.get("name")) || !(index.get("key") instanceof Document keys)) continue;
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

    private static boolean opaque(String value) {
        return value != null && value.matches("[A-Za-z0-9_-]{1,128}");
    }

    private static boolean canonical(String value) {
        return value != null && (!ObjectId.isValid(value) || value.equals(new ObjectId(value).toHexString()));
    }
}
