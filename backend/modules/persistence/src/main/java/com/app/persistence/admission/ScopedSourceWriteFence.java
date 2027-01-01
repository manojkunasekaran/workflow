package com.app.persistence.admission;

import com.mongodb.ReadConcern;
import com.mongodb.TransactionOptions;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import org.bson.Document;
import org.bson.types.ObjectId;

import java.util.List;
import java.util.Objects;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.*;

/**
 * Dormant source-writer coordination primitive. No bean, route, migration, guard
 * provisioning, production authority, or change to existing manual admission.
 * Every relevant source and admission writer must use one same-client snapshot
 * transaction and shared guard protocol before this can become an activation gate.
 */
final class ScopedSourceWriteFence {
    static final String COLLECTION = "admission_source_writer_guards";
    private static final int PROTOCOL = 1;
    private final MongoCollection<Document> rows;

    ScopedSourceWriteFence(MongoClient client, String database) {
        rows = Objects.requireNonNull(client).getDatabase(database)
                .withReadPreference(ReadPreference.primary()).withReadConcern(ReadConcern.MAJORITY)
                .withWriteConcern(WriteConcern.MAJORITY.withJournal(true)).getCollection(COLLECTION);
    }

    // A global actor guard serializes source account changes across tenant memberships.
    // A tenant guard serializes membership and published workflow source changes.
    record Scope(String guardId) {
        Scope {
            if (guardId == null || !guardId.matches("(actor:[0-9a-f]{24}|org:[A-Za-z0-9_-]{1,128})"))
                throw new IllegalArgumentException("Invalid source gate scope");
        }
        static Scope actor(ObjectId id) { return new Scope("actor:" + Objects.requireNonNull(id).toHexString()); }
        static Scope organization(String id) {
            return new Scope("org:" + Objects.requireNonNull(id));
        }
        @Override public String toString() { return "SourceGateScope[redacted]"; }
    }

    static final class NotReady extends RuntimeException {
        NotReady() { super("Source writer coordination unavailable"); }
    }

    private record Revision(Scope scope, long authority, long serial) {}

    /**
     * The caller must obtain IDs from bound authenticated source, never request parameters.
     * Call only after all source/policy checks and immediately before accepted admission
     * writes or an authorized replay return, using the SAME transaction. A successful
     * caller must commit its full decision, never commit only part of this gate.
     * Any failure attempts abort and propagates; caller closes/discards the failed session.
     */
    void fenceAdmission(ClientSession session, ObjectId verifiedActorId, String verifiedOrganizationId) {
        try {
            mutate(session, List.of(Scope.actor(verifiedActorId), Scope.organization(verifiedOrganizationId)), false);
        } catch (RuntimeException failed) {
            abort(session);
            throw failed; // preserve transient conflict labels for the shared runner
        }
    }

    /**
     * Narrow external-capability admission guard. No authenticated user is attributed:
     * caller must resolve exact current active organization, policy, capability and
     * immutable resource within this same transaction before invoking this method.
     * The full audited decision must commit together; never retain a grant for later effects.
     */
    void fenceOrganizationAdmission(ClientSession session, String verifiedOrganizationId) {
        try {
            mutate(session, List.of(Scope.organization(verifiedOrganizationId)), false);
        } catch (RuntimeException failed) {
            abort(session);
            throw failed;
        }
    }

    /**
     * Coordinate an already accepted root's initial execution claim with global actor and
     * organization source writers, after validating its committed admission and historical pin.
     * This is readiness/serialization only, NOT current user authorization or cancellation.
     * A claim and its canonical event must commit in the same transaction.
     */
    void fenceExecutionClaim(ClientSession session,ObjectId admittedActorId,String admittedOrganizationId) {
        try {
            mutate(session,List.of(Scope.actor(admittedActorId),Scope.organization(admittedOrganizationId)),false);
        } catch(RuntimeException failed) {
            abort(session);
            throw failed;
        }
    }

    /** Read-only readiness observation before waiting for a publisher; grants no worker authority. */
    void verifyExecutionClaimReady(ClientSession session,ObjectId admittedActorId,String admittedOrganizationId) {
        read(session,Scope.actor(admittedActorId));
        read(session,Scope.organization(admittedOrganizationId));
    }

    /**
     * Staged writer primitive for a complete source mutation AND canonical audit, both
     * in the same session. Caller supplies all affected scopes from verified source.
     * This method alone does not authorize, mutate source, audit or certify readiness.
     */
    void fenceMutation(ClientSession session, List<Scope> affected) {
        try {
            if (affected == null || affected.isEmpty() || affected.size() > 4
                    || affected.stream().anyMatch(Objects::isNull)
                    || affected.stream().distinct().count() != affected.size()) throw new NotReady();
            // Deterministic actor-before-org lexicographic ordering; no unbounded list.
            mutate(session, affected.stream().sorted(java.util.Comparator.comparing(Scope::guardId)).toList(), true);
        } catch (RuntimeException failed) {
            abort(session);
            throw failed;
        }
    }

    /**
     * An account-wide restriction must serialize against every session-dependent
     * admission, not just the tenant currently selected by one browser. Every such
     * admission fences this actor. A PREPARED actor may be revoked before cutover;
     * this cannot authorize anything and never creates or promotes a guard.
     */
    void fenceAccountRestriction(ClientSession session, ObjectId actor) {
        try {
            requireTransaction(session);
            var scope = Scope.actor(actor);
            var row = rows.find(session, eq("_id", scope.guardId())).first();
            if (row == null || !scope.guardId().equals(row.get("_id")) || !Integer.valueOf(PROTOCOL).equals(row.get("protocol"))
                    || !("READY".equals(row.get("state")) || "PREPARED".equals(row.get("state")))
                    || !(row.get("authorityRevision") instanceof Long rev) || rev < 1 || rev == Long.MAX_VALUE
                    || !(row.get("serialization") instanceof Long serial) || serial < 0 || serial == Long.MAX_VALUE
                    || ("PREPARED".equals(row.get("state")) && rev - 1 != serial)) throw new NotReady();
            var filter = and(eq("_id", scope.guardId()), eq("state", row.get("state")), eq("protocol", PROTOCOL),
                    eq("authorityRevision", rev), eq("serialization", serial));
            if (rows.updateOne(session, filter, combine(inc("serialization", 1L), inc("authorityRevision", 1L)))
                    .getModifiedCount() != 1L) throw new NotReady();
        } catch (RuntimeException failed) {
            abort(session);
            throw failed;
        }
    }

    private static void abort(ClientSession session) {
        // Discard the caller-owned session on failure even if abort itself is uncertain.
        try { if (session != null && session.hasActiveTransaction()) session.abortTransaction(); }
        catch (RuntimeException ignored) { /* preserve original failure; caller closes session */ }
    }

    private static void requireTransaction(ClientSession session) {
        if (session == null || !session.hasActiveTransaction()) throw new NotReady();
        TransactionOptions tx = session.getTransactionOptions();
        if (!ReadPreference.primary().equals(tx.getReadPreference())
                || !ReadConcern.SNAPSHOT.equals(tx.getReadConcern())
                || !WriteConcern.MAJORITY.withJournal(true).equals(tx.getWriteConcern())) throw new NotReady();
    }

    private void mutate(ClientSession session, List<Scope> ordered, boolean authorityChange) {
        requireTransaction(session);
        // Validate ALL rows before modifying any. A later CAS failure throws, so the
        // entire transaction must abort instead of committing a partial guard set.
        var revisions = ordered.stream().map(scope -> read(session, scope)).toList();
        for (Revision revision : revisions) {
            var filter = and(eq("_id", revision.scope().guardId()), eq("state", "READY"),
                    eq("protocol", PROTOCOL), eq("authorityRevision", revision.authority()),
                    eq("serialization", revision.serial()));
            var update = authorityChange
                    ? combine(inc("serialization", 1L), inc("authorityRevision", 1L))
                    : inc("serialization", 1L);
            if (rows.updateOne(session, filter, update).getModifiedCount() != 1L) throw new NotReady();
        }
    }

    private Revision read(ClientSession session, Scope scope) {
        Document row = rows.find(session, eq("_id", scope.guardId())).first();
        if (row == null || !scope.guardId().equals(row.get("_id")) || !"READY".equals(row.get("state"))
                || !Integer.valueOf(PROTOCOL).equals(row.get("protocol"))
                || !(row.get("authorityRevision") instanceof Long rev) || rev < 1 || rev == Long.MAX_VALUE
                || !(row.get("serialization") instanceof Long serial) || serial < 0 || serial == Long.MAX_VALUE)
            throw new NotReady();
        return new Revision(scope, rev, serial);
    }
}
