package com.app.persistence.admission;

import com.app.common.auth.AuthenticationProtocol;
import com.app.common.auth.SignInMethod;
import com.app.common.constant.CollectionNames;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Collation;
import com.mongodb.client.model.DeleteOptions;
import com.mongodb.client.model.UpdateOptions;
import org.bson.Document;
import org.bson.types.ObjectId;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.or;
import static com.mongodb.client.model.Projections.include;
import static com.mongodb.client.model.Updates.combine;
import static com.mongodb.client.model.Updates.set;

/**
 * Restrictive OIDC session source writer. Never grants privilege, changes organization,
 * creates a session or account, or installs guard/schema rows. A logout is authorized
 * only by possession of the exact presented cookie (already hashed at the HTTP boundary),
 * not by an organization membership or the ability to call another endpoint.
 */
public final class GuardedOidcSessionWriter {
    static final String SCHEMA_MARKER = "oidc-session-restriction-schema-v1";
    private static final String PROTOCOL = AuthenticationProtocol.OIDC_ID_TOKEN_V1.name();
    private static final String PARTITION = "IDENTITY_SECURITY";
    private static final String SCOPE = "OIDC";
    private static final Collation BINARY = Collation.builder().locale("simple").build();
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final ScopedSourceWriteFence fence;
    private final RequestAuditIndexReadiness indexes;

    public GuardedOidcSessionWriter(MongoClient client, String database) {
        this(client, database, Clock.systemUTC(),
                new AdmissionTransactionRunner.Limits(2, 2, Duration.ofSeconds(15)));
    }

    GuardedOidcSessionWriter(MongoClient client, String database, Clock clock, AdmissionTransactionRunner.Limits limits) {
        this(client, database, clock, limits, System::nanoTime);
    }

    GuardedOidcSessionWriter(MongoClient client, String database, Clock clock, AdmissionTransactionRunner.Limits limits,
                             LongSupplier indexMonotonicNanos) {
        if (database == null || database.isBlank()) throw new IllegalArgumentException("OIDC restriction unavailable");
        db = Objects.requireNonNull(client).getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        runner = new AdmissionTransactionRunner(client, Objects.requireNonNull(clock), Objects.requireNonNull(limits));
        fence = new ScopedSourceWriteFence(client, database);
        indexes = new RequestAuditIndexReadiness(indexMonotonicNanos);
    }

    public enum Status { REVOKED, ALREADY_INACTIVE, UNAVAILABLE, RECONCILIATION_REQUIRED }

    /**
     * The digest must originate at the cookie boundary, never in a body, path,
     * parameter or header. This cannot delete a session other than the presented one.
     */
    public Status revokeCookieSession(String hash) {
        if (hash == null || !hash.matches("[0-9a-f]{64}")) return Status.ALREADY_INACTIVE;
        return run((session, now, operation) -> {
            var sessions = db.getCollection(CollectionNames.AUTH_SESSIONS);
            var row = sessions.find(session, eq("_id", hash))
                    .projection(include("_id", "userId", "activeOrganizationId", "expiresAt",
                            "authenticationProtocol", "authenticationGrantEpoch"))
                    .collation(BINARY).hintString("_id_").maxTime(5, TimeUnit.SECONDS).first();
            if (row == null || !hash.equals(row.get("_id")) || !PROTOCOL.equals(row.get("authenticationProtocol"))
                    || !(row.get("userId") instanceof ObjectId actor)
                    || !(row.get("authenticationGrantEpoch") instanceof String epoch)
                    || !AuthenticationProtocol.validOidcGrantEpoch(epoch)
                    || !(row.get("expiresAt") instanceof Date expires) || !expires.toInstant().isAfter(now))
                return Status.ALREADY_INACTIVE; // Already unusable; expiration cleanup is not an authorization action.
            var account = account(session, actor);
            boolean currentGrant = isCurrentOidc(account, actor, epoch);

            // All session-dependent tenant admissions fence this actor, regardless of whether
            // the active org, membership or grant was removed. Do not require those privileges
            // to sign out. Organization-only capability admissions have no session dependency.
            fence.fenceAccountRestriction(session, actor);
            if (sessions.deleteOne(session, and(eq("_id", hash), eq("userId", actor),
                    eq("activeOrganizationId", row.get("activeOrganizationId")), eq("authenticationProtocol", PROTOCOL),
                    eq("authenticationGrantEpoch", epoch), eq("expiresAt", expires)),
                    new DeleteOptions().collation(BINARY)).getDeletedCount() != 1) throw unavailable();

            record(session, now, operation, "OIDC_SESSION_REVOKED", currentGrant ? actor : null, null);
            return Status.REVOKED;
        });
    }

    /**
     * Server-only caller independently observed that configured operator policy
     * no longer grants this account. Exact old grant and authority-bearing profile
     * values are compared again; a newer OIDC exchange is never overwritten.
     */
    public Status revokeObservedOperatorGrant(ObjectId actor, String expectedEpoch, String subject,
                                               String email, Boolean emailVerified) {
        if (actor == null || !AuthenticationProtocol.validOidcGrantEpoch(expectedEpoch)
                || subject == null || subject.isBlank()) return Status.ALREADY_INACTIVE;
        String replacementEpoch = UUID.randomUUID().toString();
        return run((session, now, operation) -> {
            var old = account(session, actor);
            if (!isCurrentOidc(old, actor, expectedEpoch) || !Boolean.TRUE.equals(old.get("platformAdmin"))
                    || !subject.equals(old.get("providerUserId")) || !Objects.equals(email, old.get("email"))
                    || !Objects.equals(emailVerified, old.get("oauthEmailVerified")))
                return Status.ALREADY_INACTIVE;

            // One epoch CAS invalidates that grant everywhere without an unbounded
            // session scan. Existing session rows remain inert and age out by TTL.
            fence.fenceAccountRestriction(session, actor);
            if (db.getCollection(CollectionNames.USER_ACCOUNTS).updateOne(session, and(eq("_id", actor),
                    eq("signInMethod", SignInMethod.OAUTH.name()), eq("authenticationProtocol", PROTOCOL),
                    eq("authenticationGrantEpoch", expectedEpoch), eq("platformAdmin", true),
                    eq("providerUserId", subject), eq("email", email), eq("oauthEmailVerified", emailVerified)),
                    combine(set("platformAdmin", false), set("authenticationGrantEpoch", replacementEpoch),
                            set("updatedAt", Date.from(now))), new UpdateOptions().collation(BINARY))
                    .getModifiedCount() != 1) throw unavailable();
            record(session, now, operation, "OIDC_OPERATOR_GRANT_REVOKED", null, actor);
            return Status.REVOKED;
        });
    }

    private Document account(ClientSession session, ObjectId actor) {
        var accounts = db.getCollection(CollectionNames.USER_ACCOUNTS)
                .find(session, or(eq("_id", actor), eq("_id", actor.toHexString())))
                .projection(include("_id", "signInMethod", "authenticationProtocol", "authenticationGrantEpoch",
                        "platformAdmin", "providerUserId", "email", "oauthEmailVerified"))
                .collation(BINARY).hintString("_id_").limit(2).maxTime(5, TimeUnit.SECONDS).into(new ArrayList<>());
        return accounts.size() == 1 ? accounts.getFirst() : null;
    }

    private static boolean isCurrentOidc(Document account, ObjectId actor, String epoch) {
        return account != null && actor.equals(account.get("_id"))
                && SignInMethod.OAUTH.name().equals(account.get("signInMethod"))
                && PROTOCOL.equals(account.get("authenticationProtocol"))
                && epoch.equals(account.get("authenticationGrantEpoch"));
    }

    @FunctionalInterface
    private interface Restriction {
        Status apply(ClientSession session, Instant now, String operation);
    }

    private Status run(Restriction restriction) {
        String operation = UUID.randomUUID().toString();
        RequestAuditIndexReadiness.Lease lease = null;
        try {
            lease = indexes.acquire(() -> CanonicalRequestAuditStore.verifyIndexes(db));
            if (lease == null) return Status.UNAVAILABLE;
            var checkedLease = lease;
            var outcome = runner.run((session, now) -> {
                if (!indexes.isCurrent(checkedLease)
                        || !schemaMarker().equals(db.getCollection(AcceptedRootPublication.SCHEMA)
                                .find(session, eq("_id", SCHEMA_MARKER)).hintString("_id_")
                                .maxTime(5, TimeUnit.SECONDS).first())) throw unavailable();
                Status status = restriction.apply(session, now, operation);
                if (!indexes.isCurrent(checkedLease)) throw unavailable();
                return status;
            });
            if (outcome instanceof AdmissionTransactionRunner.Committed<Status> committed) return committed.value();
            indexes.invalidate(lease);
            return outcome instanceof AdmissionTransactionRunner.Uncertain<?>
                    ? Status.RECONCILIATION_REQUIRED : Status.UNAVAILABLE;
        } catch (RuntimeException failure) {
            indexes.invalidate(lease);
            return Status.UNAVAILABLE;
        }
    }

    private void record(ClientSession session, Instant now, String operation, String action,
                        ObjectId currentActor, ObjectId target) {
        Date timestamp = Date.from(now);
        var event = new Document("_id", operation).append("eventId", operation).append("schemaVersion", 1)
                .append("partitionType", PARTITION).append("partitionScopeId", SCOPE)
                .append("operationEventKey", operationKey(operation)).append("operationId", operation)
                .append("correlationId", operation).append("domain", "AUTHENTICATION").append("action", action)
                .append("source", currentActor == null ? "SYSTEM" : "HTTP").append("producer", "oidc-session-writer")
                .append("actorKind", currentActor == null ? "SYSTEM" : "USER")
                .append("actorRef", currentActor == null ? "OIDC_SESSION_LIFECYCLE" : currentActor.toHexString())
                .append("resourceType", "AUTH_SESSION_GRANT").append("resourceId", "OIDC")
                .append("outcome", "ACCEPTED").append("occurredAt", timestamp).append("recordedAt", timestamp);
        if (target != null) event.append("targetActorRef", target.toHexString());
        db.getCollection(AcceptedRootPublication.JOURNAL).insertOne(session, event);
        db.getCollection(AcceptedRootPublication.DELIVERY).insertOne(session, new Document("_id", operation)
                .append("schemaVersion", 1).append("partitionType", PARTITION).append("partitionScopeId", SCOPE)
                .append("eventId", operation).append("sinkId", "CANONICAL_PROJECTION").append("status", "PENDING")
                .append("dueAt", timestamp).append("attempts", 0L).append("publisherFence", 0L));
    }

    private static String operationKey(String operation) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(("wap:oidc-session-restriction:v1:" + operation).getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException impossible) { throw unavailable(); }
    }

    static Document schemaMarker() {
        return new Document("_id", SCHEMA_MARKER).append("state", "PREPARATION_SCHEMA").append("protocol", 1)
                .append("guard", ScopedSourceWriteFence.COLLECTION).append("sessions", CollectionNames.AUTH_SESSIONS)
                .append("accounts", CollectionNames.USER_ACCOUNTS).append("journal", AcceptedRootPublication.JOURNAL)
                .append("delivery", AcceptedRootPublication.DELIVERY).append("partitionType", PARTITION)
                .append("partitionScopeId", SCOPE);
    }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("OIDC revocation unavailable");
    }
}
