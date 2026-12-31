package com.app.persistence.ai;

import com.app.common.auth.OrganizationRole;
import com.app.common.auth.SignInMethod;
import com.app.common.constant.CollectionNames;
import com.app.common.entity.ConnectionStatus;
import com.app.common.entity.CredentialScope;
import com.app.common.enums.WorkflowStatus;
import com.app.common.model.ai.AiReviewAuthority;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Collation;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Projections.include;

/**
 * QA-only read adapter for actual mapped metadata and a SYNTHETIC explicit review grant.
 * Not a real capability mapping or authentication system. No Spring bean or active route.
 * Fixture DB name, explicit marker, role, exact IDs and epochs are all mandatory.
 */
final class MongoAiReviewFixtureReader implements AiReviewAuthority.Reader {
    static final String GUARDS = "qa_ai_review_source_guards";
    static final String MEMBER_INDEX = "qa_ai_review_member_org_unique";
    private static final Collation BINARY = Collation.builder().locale("simple").build();
    private static final TransactionOptions SNAPSHOT = TransactionOptions.builder()
            .readPreference(ReadPreference.primary()).readConcern(ReadConcern.SNAPSHOT)
            .writeConcern(WriteConcern.MAJORITY.withJournal(true)).build();
    private final MongoClient client;
    private final MongoDatabase db;
    private final AiReviewAuthority.Actor verified;
    private final long timeoutMs;

    MongoAiReviewFixtureReader(MongoClient client, String database, AiReviewAuthority.Actor verified, Duration timeout) {
        this.client = Objects.requireNonNull(client);
        if (database == null || !database.matches("wap_qa_ai_review_[a-f0-9]{32}"))
            throw new IllegalArgumentException("Expected isolated review fixture");
        this.db = client.getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY);
        this.verified = Objects.requireNonNull(verified);
        this.timeoutMs = Objects.requireNonNull(timeout).toMillis();
        if (timeoutMs < 1) throw new IllegalArgumentException("Positive query budget required");
    }

    @Override public Optional<AiReviewAuthority.Snapshot> read(AiReviewAuthority.Actor actor, AiReviewAuthority.Request request) {
        if (!bound(actor,request)) return Optional.empty();
        try {
            if (!memberIndexReady()) return Optional.empty();
            try (ClientSession session = client.startSession()) {
                session.startTransaction(SNAPSHOT);
                try {
                    var read = readWithin(session, actor, request);
                    session.commitTransaction();
                    return read;
                } finally {
                    if (session.hasActiveTransaction()) session.abortTransaction();
                }
            }
        } catch (RuntimeException denied) {
            return Optional.empty();
        }
    }

    private boolean bound(AiReviewAuthority.Actor actor, AiReviewAuthority.Request request) {
        return verified.equals(actor) && request != null && canonical(actor.userId())
                && ObjectId.isValid(actor.userId()) && canonical(actor.organizationId())
                && canonical(request.workflowId()) && canonical(request.credentialId());
    }

    /** Caller must own the same-client transaction; no writes or commit here. */
    Optional<AiReviewAuthority.Snapshot> readWithin(ClientSession session, AiReviewAuthority.Actor actor,
                                                      AiReviewAuthority.Request request) {
        if (!bound(actor,request) || session == null || !session.hasActiveTransaction()) return Optional.empty();
        var options=session.getTransactionOptions();
        if (!ReadPreference.primary().equals(options.getReadPreference())
                || !ReadConcern.SNAPSHOT.equals(options.getReadConcern())
                || !WriteConcern.MAJORITY.withJournal(true).equals(options.getWriteConcern())
                || !memberIndexReady()) return Optional.empty();
        return snapshot(session,actor,request);
    }

    private Optional<AiReviewAuthority.Snapshot> snapshot(ClientSession session, AiReviewAuthority.Actor actor,
                                                           AiReviewAuthority.Request request) {
        String org = actor.organizationId(), owner = actor.userId();
        ObjectId userId = new ObjectId(owner);
        var account = mapped(session, CollectionNames.USER_ACCOUNTS, owner, null, "_id", "signInMethod");
        if (account == null || !userId.equals(account.get("_id"))
                || !SignInMethod.OAUTH.name().equals(account.get("signInMethod"))
                || mapped(session, CollectionNames.ORGANIZATIONS, org, null, "_id") == null) return Optional.empty();
        var members = db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS)
                .find(session, and(eq("organizationId", org), eq("userId", userId)))
                .projection(include("_id","organizationId","userId","role"))
                .collation(BINARY).hintString(MEMBER_INDEX).limit(2)
                .maxTime(timeoutMs, TimeUnit.MILLISECONDS).into(new ArrayList<>());
        if (members.size() != 1) return Optional.empty();
        var member = members.getFirst();
        if (!(member.get("_id") instanceof ObjectId) || !org.equals(member.get("organizationId"))
                || !userId.equals(member.get("userId"))
                || !OrganizationRole.ORGANIZATION_ADMIN.name().equals(member.get("role"))) return Optional.empty();

        // Never project full workflow, input data, credential secrets, name or connectedAs.
        var workflow = mapped(session, CollectionNames.WORKFLOW_DEFINITIONS, request.workflowId(), org,
                "_id","organizationId","status","draftVersion","publishedVersion");
        if (workflow == null || !WorkflowStatus.DRAFT.name().equals(workflow.get("status"))
                || workflow.get("publishedVersion") != null
                || !Integer.valueOf(request.draftVersion()).equals(workflow.get("draftVersion"))) return Optional.empty();
        var credential = mapped(session, CollectionNames.INTEGRATION_CREDENTIALS, request.credentialId(), org,
                "_id","organizationId","userId","credentialScope","connectorId","connectionStatus");
        if (credential == null || !owner.equals(credential.get("userId"))
                || !CredentialScope.PERSONAL.name().equals(credential.get("credentialScope"))
                || !ConnectionStatus.ACTIVE.name().equals(credential.get("connectionStatus"))
                || !request.provider().name().toLowerCase(Locale.ROOT).equals(credential.get("connectorId"))) return Optional.empty();

        String key = guardId(actor, request);
        var guard = db.getCollection(GUARDS).find(session, and(eq("_id",key),eq("organizationId",org),
                        eq("actorId",owner),eq("workflowId",request.workflowId()),eq("credentialId",request.credentialId())))
                .projection(include("_id","organizationId","actorId","workflowId","credentialId","fixtureReady",
                        "reviewGranted","draftVersion","editEpoch","authorityEpoch","credentialEpoch","provider"))
                .collation(BINARY).hintString("_id_").maxTime(timeoutMs, TimeUnit.MILLISECONDS).first();
        if (guard == null || !key.equals(guard.get("_id")) || !org.equals(guard.get("organizationId"))
                || !owner.equals(guard.get("actorId")) || !request.workflowId().equals(guard.get("workflowId"))
                || !request.credentialId().equals(guard.get("credentialId"))
                || !Boolean.TRUE.equals(guard.get("fixtureReady")) || !Boolean.TRUE.equals(guard.get("reviewGranted"))
                || !request.provider().name().equals(guard.get("provider"))
                || !Integer.valueOf(request.draftVersion()).equals(guard.get("draftVersion"))
                || !(guard.get("editEpoch") instanceof Long edit) || edit < 1 || edit != request.editEpoch()
                || !(guard.get("authorityEpoch") instanceof Long authority) || authority < 1
                || !(guard.get("credentialEpoch") instanceof Long credentialEpoch) || credentialEpoch < 1) return Optional.empty();
        return Optional.of(new AiReviewAuthority.Snapshot(actor,request.workflowId(),request.draftVersion(),edit,
                authority,true,true,request.credentialId(),request.provider(),CredentialScope.PERSONAL,org,owner,credentialEpoch,true));
    }

    static String guardId(AiReviewAuthority.Actor actor, AiReviewAuthority.Request request) {
        return String.join(":", "review", actor.organizationId(), actor.userId(), request.workflowId(), request.credentialId());
    }

    private Document mapped(ClientSession session, String collection, String id, String org, String... fields) {
        Object expected = ObjectId.isValid(id) ? new ObjectId(id) : id;
        Bson filter = expected instanceof ObjectId ? or(eq("_id",expected),eq("_id",id)) : eq("_id",id);
        if (org != null) filter = and(filter,eq("organizationId",org));
        var rows = db.getCollection(collection).find(session,filter).projection(include(fields))
                .collation(BINARY).hintString("_id_").limit(2).maxTime(timeoutMs,TimeUnit.MILLISECONDS).into(new ArrayList<>());
        if (rows.size()!=1) return null;
        Document row=rows.getFirst();
        return expected.equals(row.get("_id")) && (org==null || org.equals(row.get("organizationId"))) ? row:null;
    }

    static Document memberKeys() { return new Document("userId",1).append("organizationId",1); }
    private boolean memberIndexReady() {
        int scanned=0, matching=0;
        try (var cursor=db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).listIndexes()
                .maxTime(timeoutMs,TimeUnit.MILLISECONDS).iterator()) {
            while(cursor.hasNext()) {
                if (++scanned>64) return false;
                var idx=cursor.next();
                if (!MEMBER_INDEX.equals(idx.get("name")) || !(idx.get("key") instanceof Document keys)) continue;
                if (new ArrayList<>(memberKeys().entrySet()).equals(new ArrayList<>(keys.entrySet()))
                        && Boolean.TRUE.equals(idx.get("unique")) && !idx.containsKey("partialFilterExpression")
                        && !idx.containsKey("expireAfterSeconds") && !Boolean.TRUE.equals(idx.get("sparse"))
                        && !Boolean.TRUE.equals(idx.get("hidden"))
                        && (!idx.containsKey("collation") || (idx.get("collation") instanceof Document collation
                        && "simple".equals(collation.get("locale"))))) matching++;
            }
        }
        return matching==1;
    }
    private static boolean canonical(String id) { return !ObjectId.isValid(id) || id.equals(new ObjectId(id).toHexString()); }
}
