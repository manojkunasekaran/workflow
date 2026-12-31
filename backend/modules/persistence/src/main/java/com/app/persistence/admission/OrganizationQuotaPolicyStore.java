package com.app.persistence.admission;

import com.app.common.model.quota.ExecutionQuotaPolicy;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Date;
import java.util.Objects;
import java.util.UUID;

import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.*;

/**
 * Dormant effective quota tightening: no HTTP route, membership provider, entitlement writer,
 * schema provisioning or user-controlled calendar changes. Shares the admission guard and
 * transaction runner rather than maintaining an independent settings document.
 */
public final class OrganizationQuotaPolicyStore {
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final Authorization authorization;

    public OrganizationQuotaPolicyStore(MongoClient client, String database, Clock trustedClock,
                                        AdmissionTransactionRunner.Limits transactionLimits,
                                        Authorization authorization) {
        db = Objects.requireNonNull(client).getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        runner = new AdmissionTransactionRunner(client, trustedClock, transactionLimits);
        this.authorization = Objects.requireNonNull(authorization);
    }

    /** Trusted adapter supplies verified actor and tenant; never deserialize this as an untrusted DTO. */
    public record Command(String organizationId, String actorRef, long expectedRevision,
                          ExecutionQuotaPolicy.Limits production, ExecutionQuotaPolicy.Limits test) {
        public Command {
            requireOpaqueId(organizationId);
            requireOpaqueId(actorRef);
            if (expectedRevision < 1) throw new IllegalArgumentException("Invalid policy revision");
            Objects.requireNonNull(production);
            Objects.requireNonNull(test);
        }
        @Override public String toString() { return "QuotaPolicyCommand[redacted]"; }
    }

    @FunctionalInterface
    public interface Authorization {
        /**
         * Explicit quota-tighter permission for this verified actor AND organization.
         * Read only through this session, no external effects or raw user input.
         * Future grant/revoke writers must serialize on this same guard, not a separate
         * uncoordinated membership document or ambient organization context.
         */
        boolean canTighten(ClientSession session, String organizationId, String actorRef);
    }

    public enum Decision { UPDATED, NO_CHANGE, DENIED, CONFLICT, INCREASE_NOT_ALLOWED, UNAVAILABLE }
    /** Only UPDATED and NO_CHANGE carry the trusted revision; no foreign guard data leaks. */
    public record Outcome(Decision decision, Long revision) {}

    /**
     * Finite cap tightening only. A lost/unknown commit returns UNAVAILABLE, not
     * success. Reconcile authorized current revision and event before any new edit;
     * never silently rebase onto the next revision.
     */
    public Outcome tighten(Command command) {
        Objects.requireNonNull(command);
        var result = runner.run((session, now) -> execute(session, command, now));
        if (result instanceof AdmissionTransactionRunner.Committed<Outcome> committed) return committed.value();
        return outcome(Decision.UNAVAILABLE);
    }

    private Outcome execute(ClientSession session, Command command, Instant now) {
        String org = command.organizationId();
        if (!authorization.canTighten(session, org, command.actorRef())) return outcome(Decision.DENIED);
        var guards = db.getCollection(GUARDS);
        Document guard = guards.find(session, eq("_id", org)).first();
        ExecutionQuotaPolicy previous = effectivePolicy(guard, org);
        if (previous == null) return outcome(Decision.UNAVAILABLE);

        long revision = previous.revision();
        long sequence = guard.getLong("admissionSequence");
        if (revision != command.expectedRevision()) return outcome(Decision.CONFLICT);
        if (exceeds(command.production(), previous.production()) || exceeds(command.test(), previous.test()))
            return outcome(Decision.INCREASE_NOT_ALLOWED);
        if (command.production().equals(previous.production()) && command.test().equals(previous.test()))
            return new Outcome(Decision.NO_CHANGE, revision);

        long nextRevision = revision + 1;
        var next = new ExecutionQuotaPolicy(nextRevision, previous.zone(), command.production(), command.test());
        // This write conflicts with concurrent admissions, other policy writers and
        // future coordinated authorization changes on the same guard. No counter reset.
        if (guards.updateOne(session, and(eq("_id", org), eq("state", "ACTIVE"),
                        eq("revision", revision), eq("admissionSequence", sequence),
                        exists("stagedTransition", false), exists("pendingEntitlement", false)),
                combine(set("revision", nextRevision),
                        set("daily", next.production().daily()), set("monthly", next.production().monthly()),
                        set("testDaily", next.test().daily()), set("testMonthly", next.test().monthly())))
                .getModifiedCount() != 1) throw new IllegalStateException("Quota guard changed");
        recordAudit(session, command, previous, next, Date.from(now));
        return new Outcome(Decision.UPDATED, nextRevision);
    }

    /** Strict scalar BSON validation. An invalid or non-settled guard is unavailable, not unlimited. */
    private static ExecutionQuotaPolicy effectivePolicy(Document guard, String org) {
        if (guard == null || !org.equals(guard.get("_id")) || !"ACTIVE".equals(guard.get("state"))
                || (guard.containsKey("organizationId") && !org.equals(guard.get("organizationId")))
                || guard.containsKey("stagedTransition") || guard.containsKey("pendingEntitlement")
                || !(guard.get("revision") instanceof Long revision) || revision < 1 || revision == Long.MAX_VALUE
                || !(guard.get("admissionSequence") instanceof Long sequence) || sequence < 0 || sequence == Long.MAX_VALUE
                || !(guard.get("zone") instanceof String zone)
                || !(guard.get("daily") instanceof Long daily)
                || !(guard.get("monthly") instanceof Long monthly)
                || !(guard.get("testDaily") instanceof Long testDaily)
                || !(guard.get("testMonthly") instanceof Long testMonthly)) return null;
        try {
            return new ExecutionQuotaPolicy(revision, ZoneId.of(zone),
                    new ExecutionQuotaPolicy.Limits(daily, monthly),
                    new ExecutionQuotaPolicy.Limits(testDaily, testMonthly));
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private static boolean exceeds(ExecutionQuotaPolicy.Limits requested, ExecutionQuotaPolicy.Limits current) {
        return requested.daily() > current.daily() || requested.monthly() > current.monthly();
    }

    private void recordAudit(ClientSession session, Command command, ExecutionQuotaPolicy previous,
                             ExecutionQuotaPolicy next, Date time) {
        String org = command.organizationId();
        String event = UUID.randomUUID().toString();
        // Revision is server assigned, monotonic and unique within this org. No caller key/notes.
        db.getCollection(JOURNAL).insertOne(session, new Document("_id", event).append("eventId", event)
                .append("schemaVersion", 1).append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("organizationId", org).append("operationEventKey", "quota-policy-revision:" + next.revision())
                .append("operationId", event).append("correlationId", event).append("domain", "POLICY")
                .append("action", "QUOTA_POLICY_TIGHTENED").append("source", "ADMIN").append("producer", "quota-policy")
                .append("actorKind", "USER").append("actorRef", command.actorRef())
                .append("resourceType", "ORGANIZATION_QUOTA_POLICY").append("resourceId", org)
                .append("outcome", "COMPLETED").append("policyVersion", next.revision())
                .append("metadata", new Document("previousRevision", previous.revision())
                        .append("previous", capMetadata(previous)).append("effective", capMetadata(next)))
                .append("occurredAt", time).append("recordedAt", time));
        db.getCollection(DELIVERY).insertOne(session, new Document("_id", event).append("schemaVersion", 1)
                .append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("eventId", event).append("sinkId", "CANONICAL_PROJECTION")
                .append("status", "PENDING").append("dueAt", time).append("attempts", 0L).append("publisherFence", 0L));
    }

    private static Document capMetadata(ExecutionQuotaPolicy policy) {
        return new Document("daily", policy.production().daily()).append("monthly", policy.production().monthly())
                .append("testDaily", policy.test().daily()).append("testMonthly", policy.test().monthly());
    }

    private static Outcome outcome(Decision decision) { return new Outcome(decision, null); }

    private static void requireOpaqueId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,128}"))
            throw new IllegalArgumentException("Invalid opaque identity");
    }
}
