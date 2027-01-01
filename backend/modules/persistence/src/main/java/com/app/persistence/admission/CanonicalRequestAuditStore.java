package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.app.common.auth.AuthenticationProtocol;
import com.app.common.auth.SignInMethod;
import com.mongodb.ClientSessionOptions;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.springframework.data.mongodb.MongoDatabaseFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.or;
import static com.mongodb.client.model.Projections.include;

/**
 * Server-observed request handoff journal, not a resource authorization or delivery proof.
 * Only closed route identifiers, authenticated context and server-generated identity enter
 * the journal. No URL, headers, body, filters, target identifiers or session digest.
 */
public final class CanonicalRequestAuditStore {
    private static final TransactionOptions TX = TransactionOptions.builder()
            .readPreference(ReadPreference.primary()).readConcern(ReadConcern.SNAPSHOT)
            .writeConcern(WriteConcern.MAJORITY.withJournal(true)).maxCommitTime(5L, TimeUnit.SECONDS).build();
    private final MongoDatabaseFactory factory;
    private final Clock clock;
    private final RequestAuditIndexReadiness readiness;

    public CanonicalRequestAuditStore(MongoDatabaseFactory factory) {
        this(factory, Clock.systemUTC(), System::nanoTime);
    }

    CanonicalRequestAuditStore(MongoDatabaseFactory factory, Clock clock, LongSupplier monotonicNanos) {
        this.factory = Objects.requireNonNull(factory);
        this.clock = Objects.requireNonNull(clock);
        this.readiness = new RequestAuditIndexReadiness(monotonicNanos);
    }

    public enum Route {
        EXECUTION_HISTORY, EXECUTION_DETAIL, EXECUTION_TASKS, EXECUTION_STREAM, ORGANIZATION_AUDIT_LIST, HUMAN_TASK_RESPONSE, AI_PROPOSAL_VALIDATION
    }

    public enum Result { COMMITTED, DENIED, UNAVAILABLE, RECONCILIATION_REQUIRED }

    /**
     * Caller is the HTTP boundary after session and organization verification.
     * The session digest is used only to recheck exact current scope in this transaction.
     * A fresh operation is generated here, never accepted from an external caller.
     * A committed event records permission to proceed to the handler, not that it ran.
     */
    public Result record(Route route, ObjectId actor, String organization, String sessionDigest) {
        if (route == null || actor == null || organization == null || !organization.matches("[A-Za-z0-9_-]{1,128}")
                || sessionDigest == null || !sessionDigest.matches("[0-9a-f]{64}")) return Result.DENIED;

        var operation = UUID.randomUUID().toString();
        boolean commitAttempted = false;
        RequestAuditIndexReadiness.Lease lease = null;
        try {
            // Factory supplies both the database and session; never accept separate caller-selected clients.
            var db = factory.getMongoDatabase().withReadPreference(ReadPreference.primary())
                    .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
            // Runtime principals must not hold DDL privileges. Existing exact required indexes,
            // not automatic collection creation, are the deployment readiness prerequisite.
            lease = readiness.acquire(() -> verifyIndexes(db));
            if (lease == null) return Result.UNAVAILABLE;

            try (var session = factory.getSession(ClientSessionOptions.builder().causallyConsistent(false).build())) {
                session.startTransaction(TX);
                try {
                    Instant now = clock.instant();
                    var observedSession = db.getCollection(CollectionNames.AUTH_SESSIONS)
                            .find(session, eq("_id", sessionDigest))
                            .projection(include("_id", "userId", "activeOrganizationId", "expiresAt",
                                    "authenticationProtocol", "authenticationGrantEpoch"))
                            .hintString("_id_").limit(1).maxTime(5, TimeUnit.SECONDS).first();
                    if (observedSession == null || !sessionDigest.equals(observedSession.get("_id"))
                            || !actor.equals(observedSession.get("userId"))
                            || !organization.equals(observedSession.get("activeOrganizationId"))
                            || !AuthenticationProtocol.OIDC_ID_TOKEN_V1.name().equals(observedSession.get("authenticationProtocol"))
                            || !(observedSession.get("authenticationGrantEpoch") instanceof String grantEpoch)
                            || !AuthenticationProtocol.validOidcGrantEpoch(grantEpoch)
                            || !(observedSession.get("expiresAt") instanceof Date expires)
                            || !expires.toInstant().isAfter(now)) {
                        session.abortTransaction();
                        return Result.DENIED;
                    }

                    var accounts = db.getCollection(CollectionNames.USER_ACCOUNTS)
                            .find(session, or(eq("_id", actor), eq("_id", actor.toHexString())))
                            .projection(include("_id", "signInMethod", "authenticationProtocol", "authenticationGrantEpoch"))
                            .hintString("_id_").limit(2).maxTime(5, TimeUnit.SECONDS).into(new ArrayList<>());
                    if (accounts.size() != 1 || !actor.equals(accounts.getFirst().get("_id"))
                            || !SignInMethod.OAUTH.name().equals(accounts.getFirst().get("signInMethod"))
                            || !AuthenticationProtocol.OIDC_ID_TOKEN_V1.name().equals(accounts.getFirst().get("authenticationProtocol"))
                            || !grantEpoch.equals(accounts.getFirst().get("authenticationGrantEpoch"))) {
                        session.abortTransaction();
                        return Result.DENIED;
                    }

                    Date time = Date.from(now);
                    // Hash only a fresh random server-controlled UUID, not actor/session/URL.
                    // This namespace cannot be selected by clients and is not a credential.
                    String eventKey = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                            .digest(("wap:request-handoff:v1:" + operation).getBytes(StandardCharsets.US_ASCII)));
                    Document journal = new Document("_id", operation).append("eventId", operation)
                            .append("schemaVersion", 1).append("partitionType", "VERIFIED_ORG")
                            .append("partitionScopeId", organization).append("organizationId", organization)
                            .append("operationEventKey", eventKey).append("operationId", operation)
                            .append("correlationId", operation).append("domain", "REQUEST")
                            .append("action", "REQUEST_HANDLER_ADMISSION").append("source", "HTTP")
                            .append("producer", "api").append("actorKind", "USER").append("actorRef", actor.toHexString())
                            .append("resourceType", "API_ROUTE").append("resourceId", route.name())
                            .append("outcome", "ACCEPTED").append("occurredAt", time).append("recordedAt", time);
                    Document delivery = new Document("_id", operation).append("schemaVersion", 1)
                            .append("partitionType", "VERIFIED_ORG").append("partitionScopeId", organization)
                            .append("eventId", operation).append("sinkId", "CANONICAL_PROJECTION")
                            .append("status", "PENDING").append("dueAt", time)
                            .append("attempts", 0L).append("publisherFence", 0L);
                    if (!readiness.isCurrent(lease)) {
                        session.abortTransaction();
                        return Result.UNAVAILABLE;
                    }
                    db.getCollection(AcceptedRootPublication.JOURNAL).insertOne(session, journal);
                    db.getCollection(AcceptedRootPublication.DELIVERY).insertOne(session, delivery);
                    if (!readiness.isCurrent(lease)) {
                        session.abortTransaction();
                        return Result.UNAVAILABLE;
                    }
                    // No application retry/replay of an ambiguous commit, no handler invocation until confirmed.
                    commitAttempted = true;
                    session.commitTransaction();
                    return Result.COMMITTED;
                } catch (Exception failure) {
                    if (!commitAttempted) {
                        try { if (session.hasActiveTransaction()) session.abortTransaction(); }
                        catch (RuntimeException ignored) { /* close/discard session */ }
                    }
                    readiness.invalidate(lease);
                    return commitAttempted ? Result.RECONCILIATION_REQUIRED : Result.UNAVAILABLE;
                }
            }
        } catch (RuntimeException unavailable) {
            readiness.invalidate(lease);
            return commitAttempted ? Result.RECONCILIATION_REQUIRED : Result.UNAVAILABLE;
        }
    }

    private static void verifyIndexes(MongoDatabase db) {
        // Exactly one bounded metadata scan per collection per refresh, not per request.
        requireUnique(db, AcceptedRootPublication.JOURNAL, Map.of(
                AcceptedRootPublication.EVENT_INDEX, new Document("partitionType", 1)
                        .append("partitionScopeId", 1).append("operationEventKey", 1),
                "eventId_1", new Document("eventId", 1)));
        requireUnique(db, AcceptedRootPublication.DELIVERY, Map.of(
                AcceptedRootPublication.DELIVERY_INDEX, new Document("partitionType", 1)
                        .append("partitionScopeId", 1).append("eventId", 1).append("sinkId", 1)));
    }

    private static void requireUnique(MongoDatabase db, String collection, Map<String, Document> definitions) {
        int seen = 0;
        Set<String> matching = new HashSet<>();
        try (var cursor = db.getCollection(collection).listIndexes().maxTime(5, TimeUnit.SECONDS).iterator()) {
            while (cursor.hasNext()) {
                var index = cursor.next();
                if (++seen > 64) throw unavailable();
                if (!(index.get("name") instanceof String name)) throw unavailable();
                Document keys = definitions.get(name);
                if (keys == null) continue;
                if (!(index.get("key") instanceof Document existing)
                        || !new ArrayList<>(keys.entrySet()).equals(new ArrayList<>(existing.entrySet()))
                        || !Boolean.TRUE.equals(index.get("unique")) || Boolean.TRUE.equals(index.get("sparse"))
                        || Boolean.TRUE.equals(index.get("hidden")) || index.containsKey("partialFilterExpression")
                        || index.containsKey("expireAfterSeconds")
                        || (index.containsKey("collation") && (!(index.get("collation") instanceof Document collation)
                        || !"simple".equals(collation.get("locale"))))) throw unavailable();
                if (!matching.add(name)) throw unavailable();
            }
        }
        if (!matching.equals(definitions.keySet())) throw unavailable();
    }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("Canonical request audit unavailable.");
    }
}
