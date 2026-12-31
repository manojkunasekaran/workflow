package com.app.persistence.admission;

import com.app.common.model.quota.CalendarQuotaWindows;
import com.app.common.model.quota.ExecutionQuotaPolicy;
import com.app.persistence.mcp.MongoMcpInvocationFence;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.MongoCollection;
import org.bson.Document;

import java.time.Instant;
import java.time.ZoneId;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.app.persistence.admission.ManualAdmissionStore.Decision.*;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.inc;

/**
 * Dormant common new-root journal/accounting writes; no transaction ownership and no authorization
 * fallback. Its only callers must own the session and perform source-specific fresh authorization.
 * Distinct closed source variants preserve existing MANUAL_V1 identity and MCP service provenance.
 */
final class AtomicRootAdmissionWrites {
    sealed interface Source permits ManualUser, McpService {
        String organizationId();
        String actorRef();
        String workflowId();
        String namespace();
        String trigger();
        String actorKind();
        String createdBy();
        Document addIdentity(Document document);
    }
    record ManualUser(String organizationId, String actorRef, String workflowId) implements Source {
        public String namespace() { return "MANUAL_V1"; }
        public String trigger() { return "MANUAL"; }
        public String actorKind() { return "USER"; }
        public String createdBy() { return actorRef; }
        public Document addIdentity(Document document) { return document; }
    }
    /** Proof constructor is private to the freshly fenced MCP authority, not a request DTO. */
    record McpService(MongoMcpInvocationFence.Proof proof,String toolName) implements Source {
        public String organizationId() { return proof.principal().organizationId(); }
        public String actorRef() { return proof.principal().credentialId(); }
        public String workflowId() { return proof.workflow(); }
        public String namespace() { return "MCP_EMPTY_V1"; }
        public String trigger() { return "MCP"; }
        public String actorKind() { return "SERVICE_PRINCIPAL"; }
        public String createdBy() { return "mcp:" + actorRef(); }
        public Document addIdentity(Document document) {
            return document.append("mcpCredentialId",actorRef()).append("mcpSubjectId",proof.principal().subjectId())
                    .append("mcpCredentialRevision",proof.principal().credentialRevision())
                    .append("mcpPolicyRevision",proof.principal().policyRevision()).append("mcpToolName",toolName);
        }
    }

    private final MongoDatabase db;
    private final AdmissionHmac hmac;
    AtomicRootAdmissionWrites(MongoDatabase db,AdmissionHmac hmac) { this.db=db; this.hmac=hmac; }

    private static Outcome outcome(Decision decision) { return new Outcome(decision,null,null); }

    Outcome create(ClientSession session,Instant now,Source source,Pin pin,String identity,String fingerprint) {
        if (!session.hasActiveTransaction() || (source instanceof McpService && !source.workflowId().equals(pin.workflowDefinitionId())))
            throw new IllegalStateException("Invalid atomic admission context");
        String org=source.organizationId();
        Document guard = collection(GUARDS).find(session, eq("_id", org)).first();
        if (guard == null || !"ACTIVE".equals(guard.getString("state"))) return outcome(Decision.UNAVAILABLE);
        // This slice supports only settled fixed-zone effective policies; no transition/entitlement writer.
        if (guard.containsKey("stagedTransition") || guard.containsKey("pendingEntitlement"))
            return outcome(Decision.UNAVAILABLE);
        long revision = guard.getLong("revision");
        Long sequence = guard.getLong("admissionSequence");
        if (sequence == null || sequence < 0 || sequence == Long.MAX_VALUE)
            return outcome(Decision.UNAVAILABLE);
        var policy = new ExecutionQuotaPolicy(revision, ZoneId.of(guard.getString("zone")),
                new ExecutionQuotaPolicy.Limits(guard.getLong("daily"), guard.getLong("monthly")),
                new ExecutionQuotaPolicy.Limits(guard.getLong("testDaily"), guard.getLong("testMonthly")));
        var windows = CalendarQuotaWindows.at(policy, now);
        var daily = UsageBucketIdentity.document(hmac, org, ExecutionQuotaPolicy.Pool.PRODUCTION,
                policy.zone().getId(), UsageBucketIdentity.Metric.DAILY, windows.daily());
        var monthly = UsageBucketIdentity.document(hmac, org, ExecutionQuotaPolicy.Pool.PRODUCTION,
                policy.zone().getId(), UsageBucketIdentity.Metric.MONTHLY, windows.monthly());
        // Read and validate both under the same snapshot before any writes, so denial commits no mutation.
        long dailyCount = count(session, daily);
        long monthlyCount = count(session, monthly);
        if (dailyCount >= policy.production().daily()) return outcome(Decision.DAILY_QUOTA);
        if (monthlyCount >= policy.production().monthly()) return outcome(Decision.MONTHLY_QUOTA);

        // Every authorized policy writer MUST update this same guard under CAS; no mixed writer enablement.
        if (collection(GUARDS).updateOne(session, and(eq("_id", org), eq("revision", revision),
                eq("state", "ACTIVE"), eq("admissionSequence", sequence)), inc("admissionSequence", 1L)).getModifiedCount() != 1)
            throw new IllegalStateException("Guard changed");
        increment(session, daily, dailyCount);
        increment(session, monthly, monthlyCount);

        String root = UUID.randomUUID().toString();
        String event = UUID.randomUUID().toString();
        Date time = Date.from(now);
        collection(ADMISSIONS).insertOne(session, source.addIdentity(new Document("_id", identity)
                .append("organizationId", org).append("originNamespace", source.namespace())
                .append("actorRef", source.actorRef()).append("workflowId", source.workflowId())
                .append("fingerprint", fingerprint).append("digestVersion", 1)
                .append("rootExecutionId", root).append("workflowDefinitionId", pin.workflowDefinitionId())
                .append("workflowVersion", pin.version()).append("pool", "PRODUCTION")
                .append("policyRevision", revision).append("dailyBucketId", daily.getString("_id"))
                .append("monthlyBucketId", monthly.getString("_id")).append("acceptedAt", time)
                .append("eventId", event)));
        // Explicit persistence representation of existing WorkflowExecution fields; additive dormant metadata.
        collection(ROOTS).insertOne(session, source.addIdentity(new Document("_id", root)
                .append("organizationId", org).append("workflowId", source.workflowId())
                .append("workflowDefinitionId", pin.workflowDefinitionId()).append("workflowVersion", pin.version())
                .append("executionType", "ASYNC").append("status", "QUEUED").append("triggeredBy", source.trigger())
                .append("startTime", time).append("createdAt", time).append("updatedAt", time)
                .append("createdBy", source.createdBy()).append("lastModifiedBy", source.createdBy())
                .append("taskExecutionSummaries", List.of()).append("triggerInputs", new Document())
                .append("taskOutputs", new Document()).append("admissionId", identity)
                .append("pool", "PRODUCTION").append("wakeGeneration", 0L).append("workerFence", 0L)));
        collection(JOURNAL).insertOne(session, source.addIdentity(new Document("_id", event).append("eventId", event)
                .append("schemaVersion", 1).append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("organizationId", org).append("operationEventKey", digest("accepted-event-v1", identity))
                .append("operationId", root).append("correlationId", root).append("domain", "EXECUTION")
                .append("action", "ROOT_ADMISSION").append("source", source.trigger()).append("producer", "admission")
                .append("actorKind", source.actorKind()).append("actorRef", source.actorRef())
                .append("resourceType", "WORKFLOW_EXECUTION").append("resourceId", root)
                .append("workflowId", source.workflowId()).append("workflowVersion", pin.version())
                .append("rootRunId", root).append("wakeGeneration", 0L).append("outcome", "ACCEPTED")
                .append("policyVersion", revision).append("occurredAt", time).append("recordedAt", time)));
        collection(DELIVERY).insertOne(session, new Document("_id", event).append("schemaVersion", 1)
                .append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("eventId", event).append("sinkId", "CANONICAL_PROJECTION")
                .append("status", "PENDING").append("dueAt", time).append("attempts", 0L)
                .append("publisherFence", 0L));
        collection(OUTBOX).insertOne(session, new Document("_id", root + ":0").append("schemaVersion", 1)
                .append("executionId", root).append("organizationId", org).append("wakeGeneration", 0L)
                .append("status", "PENDING").append("dueAt", time).append("attempts", 0L)
                .append("publisherFence", 0L));
        return new Outcome(Decision.ACCEPTED, root, pin.version());
    }

    private long count(ClientSession session, Document bucket) {
        Document row = collection(USAGE).find(session, eq("_id", bucket.getString("_id"))).first();
        if (row == null) return 0;
        return UsageBucketIdentity.verifiedCount(bucket, row);
    }

    private void increment(ClientSession session, Document bucket, long observed) {
        // Guard serializes writers in an org including first use; update no-upsert then insert only for absence.
        var update = collection(USAGE).updateOne(session,
                and(eq("_id", bucket.getString("_id")), eq("count", observed)), inc("count", 1L));
        if (update.getModifiedCount() == 1) return;
        if (observed != 0) throw new IllegalStateException("Counter changed");
        collection(USAGE).insertOne(session, new Document(bucket).append("count", 1L));
    }

    private MongoCollection<Document> collection(String name) { return db.getCollection(name); }
    private String digest(String... parts) { return hmac.digest(parts); }
}
