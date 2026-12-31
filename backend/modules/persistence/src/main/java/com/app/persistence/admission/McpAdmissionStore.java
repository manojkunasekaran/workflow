package com.app.persistence.admission;

import com.app.persistence.mcp.MongoMcpInvocationFence;
import com.app.common.constant.CollectionNames;
import com.mongodb.client.model.Collation;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import static com.mongodb.client.model.Projections.include;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;

import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.mongodb.client.model.Filters.*;

/**
 * Dormant empty-input MCP service root admission. No live server, SDK, controller, bean, worker
 * or migration. A trusted QA caller supplies only token, exact tool name and idempotency key;
 * tenant/credential/subject/workflow/pin are derived freshly in the same owned transaction.
 */
public final class McpAdmissionStore {
    public record Request(String token,String toolName,String idempotencyKey) {
        public Request {
            if (token == null || token.length() != "wap_mcp_v1_".length()+43
                    || toolName == null || toolName.length()>128 || toolName.isBlank()
                    || idempotencyKey == null || idempotencyKey.isBlank()
                    || !StandardCharsets.UTF_8.newEncoder().canEncode(idempotencyKey)
                    || idempotencyKey.getBytes(StandardCharsets.UTF_8).length>128)
                throw new IllegalArgumentException("Invalid MCP admission request");
        }
        @Override public String toString() { return "McpAdmissionRequest[redacted]"; }
    }
    public enum Status { ACCEPTED, REPLAYED, CONFLICT, DAILY_QUOTA, MONTHLY_QUOTA, UNAVAILABLE }
    public record Result(Status status,String rootId,Integer version) {
        @Override public String toString() { return "McpAdmissionResult[" + status + "]"; }
    }

    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final AdmissionHmac hmac;
    private final MongoMcpInvocationFence fence;
    private final Clock clock;

    public McpAdmissionStore(MongoClient client,String database,Clock clock,
                             AdmissionTransactionRunner.Limits limits,byte[] stableHmacKey) {
        this.db=Objects.requireNonNull(client).getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        this.clock=Objects.requireNonNull(clock);
        this.runner=new AdmissionTransactionRunner(client,clock,limits);
        this.hmac=new AdmissionHmac(stableHmacKey);
        this.fence=new MongoMcpInvocationFence(client,db,clock);
    }

    public Result admit(Request request) {
        Objects.requireNonNull(request);
        var durable=runner.runDeciding((session,now)->execute(session,now,request));
        if (durable instanceof AdmissionTransactionRunner.Committed<Result> accepted) return accepted.value();
        if (durable instanceof AdmissionTransactionRunner.RolledBack<Result> denied) return denied.value();
        // Same generic result for invalid, revoked, unavailable or uncertain. Reuse exact key.
        return unavailable();
    }

    private AdmissionTransactionRunner.Disposition<Result> execute(ClientSession session,Instant now,Request request) {
        var proof=fence.verifyAndFence(session,request.token(),request.toolName());
        var source=new AtomicRootAdmissionWrites.McpService(proof,request.toolName());
        String org=source.organizationId(), credential=source.actorRef(), subject=proof.principal().subjectId();
        int pin=Math.toIntExact(proof.pin());
        if (!hasExplicitEmptyInputSnapshot(session,source,pin)) return rollback(unavailable());
        // Identity deliberately excludes workflow/pin: same key after tool remap or republish is a
        // conflict, never a new execution. Fingerprint binds exact immutable source and empty input.
        String identity=hmac.digest("mcp-empty-admission-v1",org,credential,subject,request.toolName(),request.idempotencyKey());
        String fingerprint=hmac.digest("mcp-empty-input-fingerprint-v1",org,credential,subject,request.toolName(),
                source.workflowId(),Integer.toString(pin));
        Document existing=db.getCollection(ADMISSIONS).find(session,and(eq("_id",identity),eq("organizationId",org),
                eq("originNamespace",source.namespace()),eq("actorRef",credential),eq("mcpSubjectId",subject),
                eq("mcpToolName",request.toolName()))).first();
        if (existing != null) {
            Result replay=replay(session,existing,source,identity,fingerprint,pin);
            return rollback(clock.instant().isBefore(proof.principal().expiresAt()) ? replay : unavailable());
        }
        // A malformed alias of this unique identity cannot insert; the owned transaction aborts.
        var written=new AtomicRootAdmissionWrites(db,hmac).create(session,now,source,
                new Pin(source.workflowId(),pin),identity,fingerprint);
        if (!clock.instant().isBefore(proof.principal().expiresAt())) return rollback(unavailable());
        if (written.decision()!=Decision.ACCEPTED) {
            Status status=switch(written.decision()) {
                case DAILY_QUOTA -> Status.DAILY_QUOTA;
                case MONTHLY_QUOTA -> Status.MONTHLY_QUOTA;
                default -> Status.UNAVAILABLE;
            };
            return rollback(new Result(status,null,null));
        }
        return new AdmissionTransactionRunner.Commit<>(new Result(Status.ACCEPTED,written.rootId(),written.version()));
    }

    /**
     * Actual mapped MCP tool input schema derives from WorkflowVersion.inputs. An absent/null,
     * malformed or nonempty list (even optional parameters) is not the exact empty contract.
     * Only asynchronous EXECUTION_ID response is supported; no task-output wait or schema fallback.
     * Limit to the already-fenced immutable tenant/workflow/pin. Query filters out nonempty raw
     * input fields before projection; no input values are loaded, logged or persisted.
     */
    private boolean hasExplicitEmptyInputSnapshot(ClientSession session,AtomicRootAdmissionWrites.McpService source,int pin) {
        var rows=db.getCollection(CollectionNames.WORKFLOW_VERSIONS).find(session,and(
                eq("organizationId",source.organizationId()),eq("workflowDefinitionId",source.workflowId()),
                eq("version",pin),eq("snapshotType","PUBLISHED"),size("inputs",0),
                eq("trigger.type","MCP"),eq("trigger.mcp.active",true),eq("trigger.mcp.toolName",source.toolName()),
                eq("trigger.mcp.responseMode","EXECUTION_ID"),exists("trigger.mcp.inputSchema",false)))
                .projection(include("organizationId","workflowDefinitionId","version","snapshotType","inputs",
                        "trigger.type","trigger.mcp.active","trigger.mcp.toolName","trigger.mcp.responseMode","trigger.mcp.responseTaskId"))
                .collation(Collation.builder().locale("simple").build()).hintString("org_workflow_version_unique")
                .limit(2).maxTime(1500,TimeUnit.MILLISECONDS).into(new ArrayList<>());
        if (rows.size()!=1) return false;
        Document row=rows.getFirst();
        return source.organizationId().equals(row.get("organizationId"))
                && source.workflowId().equals(row.get("workflowDefinitionId")) && Integer.valueOf(pin).equals(row.get("version"))
                && "PUBLISHED".equals(row.get("snapshotType")) && row.get("inputs") instanceof List<?> inputs && inputs.isEmpty()
                && row.get("trigger") instanceof Document trigger && "MCP".equals(trigger.get("type"))
                && trigger.get("mcp") instanceof Document mcp && Boolean.TRUE.equals(mcp.get("active"))
                && source.toolName().equals(mcp.get("toolName")) && "EXECUTION_ID".equals(mcp.get("responseMode"))
                && mcp.get("responseTaskId")==null;
    }

    private Result replay(ClientSession session,Document existing,AtomicRootAdmissionWrites.McpService source,
                          String identity,String fingerprint,int pin) {
        // Every matched identity is confirmed as exact scalar, not Mongo array equality.
        if (!identity.equals(existing.get("_id")) || !source.organizationId().equals(existing.get("organizationId"))
                || !source.namespace().equals(existing.get("originNamespace")) || !source.actorRef().equals(existing.get("actorRef"))
                || !sameService(existing,source) || !"PRODUCTION".equals(existing.get("pool"))
                || !Integer.valueOf(1).equals(existing.get("digestVersion"))
                || !(existing.get("fingerprint") instanceof String saved) || !saved.matches("[0-9a-f]{64}")
                || !(existing.get("rootExecutionId") instanceof String rootId) || !rootId.matches("[A-Za-z0-9_-]{1,128}"))
            return unavailable();
        if (!fingerprint.equals(saved)) return new Result(Status.CONFLICT,null,null);
        if (!source.workflowId().equals(existing.get("workflowId"))
                || !source.workflowId().equals(existing.get("workflowDefinitionId"))
                || !Integer.valueOf(pin).equals(existing.get("workflowVersion"))) return unavailable();
        Document root=db.getCollection(ROOTS).find(session,and(eq("_id",rootId),eq("organizationId",source.organizationId()),
                eq("workflowDefinitionId",source.workflowId()),eq("workflowVersion",pin),eq("admissionId",identity))).first();
        if (root==null || !rootId.equals(root.get("_id")) || !source.organizationId().equals(root.get("organizationId"))
                || !source.workflowId().equals(root.get("workflowId")) || !source.workflowId().equals(root.get("workflowDefinitionId"))
                || !Integer.valueOf(pin).equals(root.get("workflowVersion")) || !identity.equals(root.get("admissionId"))
                || !"ASYNC".equals(root.get("executionType")) || !"MCP".equals(root.get("triggeredBy"))
                || !"PRODUCTION".equals(root.get("pool")) || !source.createdBy().equals(root.get("createdBy"))
                || !sameService(root,source)) return unavailable();
        return new Result(Status.REPLAYED,rootId,pin);
    }

    private static boolean sameService(Document row,AtomicRootAdmissionWrites.McpService source) {
        return source.actorRef().equals(row.get("mcpCredentialId"))
                && source.proof().principal().subjectId().equals(row.get("mcpSubjectId"))
                && source.toolName().equals(row.get("mcpToolName"))
                && Long.valueOf(source.proof().principal().credentialRevision()).equals(row.get("mcpCredentialRevision"))
                && Long.valueOf(source.proof().principal().policyRevision()).equals(row.get("mcpPolicyRevision"));
    }
    private static AdmissionTransactionRunner.Rollback<Result> rollback(Result value) {
        return new AdmissionTransactionRunner.Rollback<>(value);
    }
    private static Result unavailable() { return new Result(Status.UNAVAILABLE,null,null); }
}
