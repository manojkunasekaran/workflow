package com.app.persistence.admission;

import com.app.common.auth.OrganizationRole;
import com.app.common.auth.SignInMethod;
import com.app.common.auth.AuthenticationProtocol;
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

import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Projections.include;

/**
 * Dormant preparation primitive for actual mapped OAuth/session authority.
 * No bean, API, startup operation, READY transition or durable acceptance.
 * The caller supplies server-verified context only (not an HTTP DTO).
 */
final class SourceAuthorityPreparation {
    static final String MEMBER_INDEX = "manual_admission_member_org_unique";
    static final String PREPARATION_MARKER = "source-authority-preparation-v1";
    private static final Collation BINARY = Collation.builder().locale("simple").build();
    private final MongoDatabase db;

    SourceAuthorityPreparation(MongoClient client, String database) {
        db = Objects.requireNonNull(client).getDatabase(database)
                .withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY)
                .withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
    }

    /** SessionOrganizationContextFilter sets the persisted SHA-256 id in AuthContext. */
    record BoundContext(ObjectId actor, String organization, String sessionHash) {
        BoundContext {
            Objects.requireNonNull(actor);
            if (organization == null || !organization.matches("[A-Za-z0-9_-]{1,128}")
                    || (ObjectId.isValid(organization) && !organization.equals(new ObjectId(organization).toHexString()))
                    || sessionHash == null || !sessionHash.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("Invalid bound source context");
        }
        @Override public String toString() { return "BoundSourceContext[redacted]"; }
    }

    private static void requireTransaction(ClientSession session) {
        if (session == null || !session.hasActiveTransaction())
            throw new ScopedSourceWriteFence.NotReady();
        var options = session.getTransactionOptions();
        if (!ReadPreference.primary().equals(options.getReadPreference())
                || !ReadConcern.SNAPSHOT.equals(options.getReadConcern())
                || !WriteConcern.MAJORITY.withJournal(true).equals(options.getWriteConcern()))
            throw new ScopedSourceWriteFence.NotReady();
    }

    /**
     * Re-reads current session, OAuth account, mapped organization and exact role in
     * the same transaction. This snapshot evidence is not a revocation fence:
     * existing session/account/role writers are not yet cooperating.
     */
    boolean hasCurrentOrganizationAdmin(ClientSession session, BoundContext context, Instant now) {
        return hasCurrentMembership(session, context, now, true);
    }

    /** Explicit MEMBER or ORGANIZATION_ADMIN role for narrow manual admission; never global fallback. */
    boolean hasCurrentOrganizationMember(ClientSession session, BoundContext context, Instant now) {
        return hasCurrentMembership(session, context, now, false);
    }

    private boolean hasCurrentMembership(ClientSession session, BoundContext context, Instant now, boolean adminOnly) {
        requireTransaction(session);
        Objects.requireNonNull(context);
        Objects.requireNonNull(now);
        // An OAuth non-operator membership cannot authorize new admission in
        // either legacy reserved organization, even if the row survived migration.
        if ("platform-admin-org".equals(context.organization()) || "demo-org".equals(context.organization())) {
            return false;
        }
        var authSession = db.getCollection(CollectionNames.AUTH_SESSIONS).find(session,
                        and(eq("_id",context.sessionHash()),eq("userId",context.actor()),
                                eq("activeOrganizationId",context.organization())))
                .projection(include("_id","userId","activeOrganizationId","expiresAt",
                        "authenticationProtocol","authenticationGrantEpoch"))
                .collation(BINARY).hintString("_id_").maxTime(5,TimeUnit.SECONDS).first();
        if (authSession == null || !context.sessionHash().equals(authSession.get("_id"))
                || !context.actor().equals(authSession.get("userId"))
                || !context.organization().equals(authSession.get("activeOrganizationId"))
                || !AuthenticationProtocol.OIDC_ID_TOKEN_V1.name().equals(authSession.get("authenticationProtocol"))
                || !(authSession.get("authenticationGrantEpoch") instanceof String grantEpoch)
                || !AuthenticationProtocol.validOidcGrantEpoch(grantEpoch)
                || !(authSession.get("expiresAt") instanceof Date expiry)
                || !expiry.toInstant().isAfter(now)) return false;

        var accounts = db.getCollection(CollectionNames.USER_ACCOUNTS).find(session,
                        or(eq("_id",context.actor()),eq("_id",context.actor().toHexString())))
                .projection(include("_id","signInMethod","platformAdmin","authenticationProtocol","authenticationGrantEpoch"))
                .collation(BINARY).hintString("_id_").limit(2).maxTime(5,TimeUnit.SECONDS)
                .into(new ArrayList<>());
        if (accounts.size()!=1 || !context.actor().equals(accounts.getFirst().get("_id"))
                || !SignInMethod.OAUTH.name().equals(accounts.getFirst().get("signInMethod"))
                || !AuthenticationProtocol.OIDC_ID_TOKEN_V1.name().equals(accounts.getFirst().get("authenticationProtocol"))
                || !grantEpoch.equals(accounts.getFirst().get("authenticationGrantEpoch"))
                || !Boolean.FALSE.equals(accounts.getFirst().get("platformAdmin"))) return false;

        String organization = context.organization();
        Object expected = ObjectId.isValid(organization) ? new ObjectId(organization) : organization;
        var organizations = db.getCollection(CollectionNames.ORGANIZATIONS).find(session,
                        or(eq("_id",expected),eq("_id",organization)))
                .projection(include("_id")).collation(BINARY).hintString("_id_").limit(2)
                .maxTime(5,TimeUnit.SECONDS).into(new ArrayList<>());
        if (organizations.size()!=1 || !expected.equals(organizations.getFirst().get("_id"))) return false;

        var members = db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS).find(session,
                        and(eq("userId",context.actor()),eq("organizationId",organization)))
                .projection(include("_id","userId","organizationId","role"))
                .collation(BINARY).hintString(MEMBER_INDEX).limit(2).maxTime(5,TimeUnit.SECONDS)
                .into(new ArrayList<>());
        if (members.size()!=1) return false;
        var member = members.getFirst();
        return member.get("_id") instanceof ObjectId && context.actor().equals(member.get("userId"))
                && organization.equals(member.get("organizationId"))
                && (OrganizationRole.ORGANIZATION_ADMIN.name().equals(member.get("role"))
                    || (!adminOnly && OrganizationRole.MEMBER.name().equals(member.get("role"))));
    }

    /**
     * Explicit maintenance-only preparation; create only PREPARED guards, never READY.
     * Caller must use the transaction runner and provide an independently approved
     * migration audit. No existing guard state may be reset. In particular, an
     * uncoordinated legacy writer can invalidate this preparation at any time;
     * PREPARED is permanently non-authorizing until a separately reviewed cutover.
     */
    void prepare(ClientSession session, BoundContext context, Instant now) {
        try {
            if (!hasCurrentOrganizationAdmin(session,context,now))
                throw new ScopedSourceWriteFence.NotReady();
            var guards = db.getCollection(ScopedSourceWriteFence.COLLECTION);
            // A separately provisioned marker proves this is the explicit preparation
            // schema; no implicit collection creation or auto-provisioned marker.
            if (!new Document("_id",PREPARATION_MARKER).append("state","PREPARATION_SCHEMA")
                    .append("protocol",1).equals(guards.find(session,eq("_id",PREPARATION_MARKER)).first()))
                throw new ScopedSourceWriteFence.NotReady();
            var scopes = List.of(ScopedSourceWriteFence.Scope.actor(context.actor()),
                    ScopedSourceWriteFence.Scope.organization(context.organization()));
            for (var scope : scopes) {
                var row = guards.find(session,eq("_id",scope.guardId())).first();
                if (row != null && !isPrepared(scope, row))
                    throw new ScopedSourceWriteFence.NotReady();
            }
            for (var scope : scopes) {
                if (guards.find(session,eq("_id",scope.guardId())).first()==null)
                    guards.insertOne(session,prepared(scope));
            }
        } catch (RuntimeException failure) {
            try { if (session != null && session.hasActiveTransaction()) session.abortTransaction(); }
            catch (RuntimeException ignored) { /* caller discards session */ }
            throw failure;
        }
    }

    private static boolean isPrepared(ScopedSourceWriteFence.Scope scope, Document row) {
        if (prepared(scope).equals(row)) return true;
        // Only account revocations can advance a PREPARED guard. Preparation remains
        // insert-only and will not reset this history or grant authority.
        return scope.guardId().startsWith("actor:") && row.get("authorityRevision") instanceof Long rev
                && row.get("serialization") instanceof Long serial && rev >= 1 && serial == rev - 1
                && prepared(scope).append("authorityRevision", rev).append("serialization", serial).equals(row);
    }

    private static Document prepared(ScopedSourceWriteFence.Scope scope) {
        return new Document("_id",scope.guardId()).append("state","PREPARED")
                .append("protocol",1).append("authorityRevision",1L).append("serialization",0L);
    }
}
