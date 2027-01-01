package com.app.persistence.admission;

import com.app.common.auth.OrganizationRole;
import com.mongodb.client.MongoClient;
import org.bson.types.ObjectId;

import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

/**
 * Narrow product adapter for the existing fenced membership CAS. Caller binds its
 * verified server session; the store independently revalidates current source
 * authority, exact scope, preparation/cutover markers and all affected READY
 * fences in the same transaction as mutation and immutable audit+outbox.
 * No provisioning, new memberships, platform fallback or legacy writer.
 */
public final class GuardedOrganizationMembershipWriter {
    private final OrganizationMembershipMutation store;

    public GuardedOrganizationMembershipWriter(MongoClient client, String verifiedDatabase, byte[] stableAuditKey) {
        this(client, verifiedDatabase, Clock.systemUTC(),
                new AdmissionTransactionRunner.Limits(2, 2, Duration.ofSeconds(15)), stableAuditKey);
    }

    GuardedOrganizationMembershipWriter(MongoClient client, String verifiedDatabase, Clock clock,
                                        AdmissionTransactionRunner.Limits limits, byte[] stableAuditKey) {
        if (verifiedDatabase == null || verifiedDatabase.isBlank() || stableAuditKey == null
                || stableAuditKey.length != 32) throw new IllegalArgumentException("Guarded membership writer unavailable");
        store = new OrganizationMembershipMutation(Objects.requireNonNull(client), verifiedDatabase,
                Objects.requireNonNull(clock), Objects.requireNonNull(limits), stableAuditKey);
    }

    public enum Status { ACCEPTED, REPLAYED, DENIED, CONFLICT, UNAVAILABLE, RECONCILIATION_REQUIRED }
    /** Immutable mutation receipt, not current role or projection-delivery status. */
    public record Result(Status status, String eventId) {}

    public Result changeRole(ObjectId actor, String organization, String sessionHash, String membershipId,
                             OrganizationRole expected, OrganizationRole replacement) {
        return apply(actor, organization, sessionHash, membershipId, expected,
                OrganizationMembershipMutation.Operation.ROLE_CHANGE, replacement);
    }

    public Result revoke(ObjectId actor, String organization, String sessionHash,
                         String membershipId, OrganizationRole expected) {
        return apply(actor, organization, sessionHash, membershipId, expected,
                OrganizationMembershipMutation.Operation.REVOKE, null);
    }

    private Result apply(ObjectId actor, String org, String sessionHash, String membershipId, OrganizationRole expected,
                         OrganizationMembershipMutation.Operation action, OrganizationRole replacement) {
        if (actor == null || membershipId == null || !membershipId.matches("[0-9a-f]{24}") || expected == null)
            return new Result(Status.DENIED, null);
        OrganizationMembershipMutation.Command command;
        try {
            var context = new SourceAuthorityPreparation.BoundContext(actor, org, sessionHash);
            // This operation identity is fresh and generated only on the server.
            command = new OrganizationMembershipMutation.Command(context, new ObjectId(membershipId),
                    expected, action, replacement, UUID.randomUUID());
        } catch (RuntimeException rejected) {
            return new Result(Status.DENIED, null);
        }
        final OrganizationMembershipMutation.Outcome outcome;
        try { outcome = store.mutate(command); }
        catch (RuntimeException unknown) { return new Result(Status.RECONCILIATION_REQUIRED, null); }
        return new Result(switch (outcome.decision()) {
            case ACCEPTED -> Status.ACCEPTED;
            case REPLAYED -> Status.REPLAYED;
            case DENIED -> Status.DENIED;
            case CONFLICT -> Status.CONFLICT;
            case UNAVAILABLE -> Status.UNAVAILABLE;
            case RECONCILIATION_REQUIRED -> Status.RECONCILIATION_REQUIRED;
        }, outcome.eventId());
    }
}
