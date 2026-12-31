package com.app.persistence.admission;

import com.app.crypto.payload.NativeHashResult;
import com.app.common.graph.DurableLinearGraphValidator;
import com.app.crypto.payload.NativeHashResult.Identity;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import org.bson.BsonType;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.Binary;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.app.persistence.admission.TaskOccurrenceStore.OCCURRENCES;
import static com.app.persistence.admission.WorkerLeaseStore.*;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.*;

/** QA-only ordered native proof; not production execution/authorization or recovery. */
final class NativeMultiResultStore {
    static final String PLAN = NativeClassifiedResultStore.PLAN;
    static final String STAGED = NativeClassifiedResultStore.STAGED;
    static final String TERMINAL = "NATIVE_MULTI_PROOF_COMPLETED";
    private static final String KIND = "NATIVE_MULTI_HASH_CIPHERTEXT_PROOF_V1";
    private final MongoClient client;
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final Clock clock;
    private final Duration maximumRetention;
    NativeMultiResultStore(MongoClient client, String database, Clock clock,
                            AdmissionTransactionRunner.Limits limits, Duration maximumRetention) {
        this.client = Objects.requireNonNull(client);
        db = client.getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        this.clock = Objects.requireNonNull(clock);
        if (maximumRetention == null || maximumRetention.isZero() || maximumRetention.isNegative())
            throw new IllegalArgumentException("Positive staging retention required");
        this.maximumRetention = maximumRetention;
        runner = new AdmissionTransactionRunner(client, clock, limits);
    }
    static final class StoreUnavailable extends RuntimeException {
        StoreUnavailable() { super("Native multi checkpoint unavailable"); }
    }
    /** Trusted same-process artifact only, not durable input or a recovery capability. */
    record Evidence(NativeHashResult artifact, Instant expiry) {
        Evidence { Objects.requireNonNull(artifact); Objects.requireNonNull(expiry); }
        @Override public String toString() { return "NativeMultiEvidence[redacted]"; }
    }

    private record Verified(Document root, Document binding, List<String> tasks, List<Document> rows) {}
    private boolean proper(Lease lease, Identity id, MongoDurableGraphResolver graph, List<Evidence> prior) {
        return lease != null && id != null && graph != null && graph.isBoundTo(client, db.getName())
                && prior != null && prior.size() == id.ordinal() && prior.size() < DurableLinearGraphValidator.MAX_STEPS
                && prior.stream().noneMatch(Objects::isNull) && lease.fence() == id.fence()
                && lease.intent().wakeGeneration() == id.wakeGeneration()
                && lease.intent().organizationId().equals(id.organizationId())
                && lease.intent().executionId().equals(id.rootExecutionId());
    }

    /** First prepare binds the whole immutable plan. Each subsequent prepare requires prior exact evidence. */
    boolean prepare(Lease lease, Identity id, MongoDurableGraphResolver graph, List<Evidence> prior) {
        if (!proper(lease,id,graph,prior)) return false;
        List<Evidence> evidence = List.copyOf(prior);
        boolean prepared = transaction((session,now)-> {
            var v = verify(session,lease,id,graph,evidence,now,false);
            if (v == null) return false;
            Date written = Date.from(clock.instant());
            if (!lease.expiresAt().isAfter(written.toInstant()) || !fresh(evidence,written)) return false;
            Bson filter = and(eligible(lease,id,written), exists("pendingTaskOccurrenceId",false),
                    rootBindingFilter(id,v.binding()));
            touchPrior(session,evidence,v.rows());
            var update = combine(set(PLAN,v.binding()),set("taskOccurrenceCursor",id.ordinal()),
                    set("pendingTaskOccurrenceId",attemptId(id)),set("updatedAt",written));
            if (collection(ROOTS).updateOne(session,filter,update).getModifiedCount()!=1) throw new StoreUnavailable();
            collection(OCCURRENCES).insertOne(session, identityRow(v.root(),lease,id).append("state","PREPARED")
                    .append("preparedAt",written));
            audit(session,v.root(),lease,id,"NATIVE_MULTI_PREPARED",written,"ACCEPTED");
            return true;
        });
        if (prepared && !lease.expiresAt().isAfter(clock.instant())) throw new StoreUnavailable();
        return prepared;
    }
    boolean stage(Lease lease, Identity id, MongoDurableGraphResolver graph, List<Evidence> prior, Evidence next) {
        if (!proper(lease,id,graph,prior) || next == null || !id.equals(next.artifact().identity())) return false;
        Document ciphertext = encrypted(next.artifact());
        return ciphertext != null && transition(lease,id,graph,List.copyOf(prior),next.expiry(),ciphertext);
    }
    boolean markUnknown(Lease lease, Identity id, MongoDurableGraphResolver graph, List<Evidence> prior) {
        if (!proper(lease,id,graph,prior)) return false;
        return transition(lease,id,graph,List.copyOf(prior),null,null);
    }
    private boolean transition(Lease lease, Identity id, MongoDurableGraphResolver graph, List<Evidence> prior,
                               Instant expiry, Document ciphertext) {
        boolean stage = ciphertext != null;
        return transaction((session,now)-> {
            if (stage && (!expiry.isAfter(now) || Duration.between(now,expiry).compareTo(maximumRetention)>0)) return false;
            var v = verify(session,lease,id,graph,prior,now,true);
            if (v == null) return false;
            Document prepared = v.rows().getLast();
            Date written=Date.from(clock.instant());
            if (!lease.expiresAt().isAfter(written.toInstant()) || !fresh(prior,written)
                    || written.before(prepared.getDate("preparedAt")) || (stage && !Date.from(expiry).after(written))) return false;
            Bson filter=and(eligible(lease,id,written),eq(PLAN,v.binding()),
                    eq("taskOccurrenceCursor",id.ordinal()),exact("pendingTaskOccurrenceId",attemptId(id)));
            touchPrior(session,prior,v.rows());
            Bson rootUpdate=stage?combine(set("taskOccurrenceCursor",id.ordinal()+1),unset("pendingTaskOccurrenceId"),set("updatedAt",written))
                    :combine(set("taskOccurrenceBlocked",true),set("updatedAt",written));
            if (collection(ROOTS).updateOne(session,filter,rootUpdate).getModifiedCount()!=1) throw new StoreUnavailable();
            Bson resultUpdate=combine(set("state",stage?STAGED:"OUTCOME_UNKNOWN"),set("resolvedAt",written));
            if(stage) resultUpdate=combine(resultUpdate,set("nativeCiphertext",ciphertext),set("nativeCiphertextExpiresAt",Date.from(expiry)));
            if(collection(OCCURRENCES).updateOne(session,and(eq("_id",attemptId(id)),exact("organizationId",id.organizationId()),
                    exact("state","PREPARED"),eq("preparedAt",prepared.getDate("preparedAt")),
                    exists("nativeCiphertext",false)),resultUpdate).getModifiedCount()!=1) throw new StoreUnavailable();
            audit(session,v.root(),lease,id,stage?"NATIVE_MULTI_STAGED":"NATIVE_MULTI_UNKNOWN",written,stage?"ACCEPTED":"UNKNOWN");
            return true;
        });
    }

    /** All exact stages plus same immutable plan; never complete from stored envelope alone. */
    boolean complete(Lease lease, MongoDurableGraphResolver graph, List<Evidence> evidence) {
        if (evidence==null || evidence.size()<2 || evidence.size()>DurableLinearGraphValidator.MAX_STEPS
                || evidence.stream().anyMatch(Objects::isNull)) return false;
        List<Evidence> artifacts=List.copyOf(evidence);
        Identity last=artifacts.getLast().artifact().identity();
        if (!proper(lease,last,graph,artifacts.subList(0,artifacts.size()-1))) return false;
        return transaction((session,now)-> {
            Date evaluated=Date.from(now);
            Bson eligible=eligible(lease,last,evaluated);
            Document root=collection(ROOTS).find(session,and(eligible,scalar(PLAN,BsonType.DOCUMENT),
                    scalar("taskOccurrenceCursor",BsonType.INT64),eq("taskOccurrenceCursor",(long)artifacts.size()),exists("pendingTaskOccurrenceId",false),
                    exists("nativeCompletedAt",false))).first();
            if(root==null || !admittedAndHeld(session,root,lease))return false;
            List<String> tasks=actualPlan(session,last,graph);
            if(tasks==null || tasks.size()!=artifacts.size())return false;
            var bound=binding(root,lease,last,tasks);
            if(!bound.equals(root.get(PLAN)))return false;
            var rows=rows(session,last,tasks.size());
            if(rows.size()!=tasks.size() || !allStaged(rows,root,lease,last,tasks,artifacts,evaluated))return false;
            Date written=Date.from(clock.instant());
            if(!lease.expiresAt().isAfter(written.toInstant()) || !fresh(artifacts,written))return false;
            long epoch=root.getLong("concurrencySlotEpoch");
            Bson slotFilter=and(eq("_id",last.rootExecutionId()),scalar("schemaVersion",BsonType.INT32),eq("schemaVersion",1),
                    exact("organizationId",last.organizationId()),exact("rootExecutionId",last.rootExecutionId()),
                    scalar("wakeGeneration",BsonType.INT64),eq("wakeGeneration",last.wakeGeneration()),
                    scalar("workerFence",BsonType.INT64),eq("workerFence",last.fence()),exact("status","HELD"),
                    scalar("inventoryEpoch",BsonType.INT64),eq("inventoryEpoch",epoch),scalar("policyRevision",BsonType.INT64),
                    gt("policyRevision",0L),lt("policyRevision",Long.MAX_VALUE),scalar("acquiredAt",BsonType.DATE_TIME),
                    exists("releasedAt",false),exists("releasePolicyRevision",false),exists("releaseEvidenceKind",false));
            Document slot=collection(CONCURRENCY_SLOTS).find(session,slotFilter).first();
            if(slot==null)return false;
            Document guard=collection(GUARDS).find(session,and(readyConcurrencyGuard(last.organizationId()),
                    eq("concurrencyEpoch",epoch),gt("concurrencyInUse",0L),gte("revision",slot.getLong("policyRevision")))).first();
            if(guard==null)return false;
            long revision=guard.getLong("revision");
            if(collection(GUARDS).updateOne(session,and(readyConcurrencyGuard(last.organizationId()),eq("concurrencyEpoch",epoch),
                    eq("revision",revision),eq("concurrencyCap",guard.getLong("concurrencyCap")),
                    eq("concurrencyInUse",guard.getLong("concurrencyInUse"))),inc("concurrencyInUse",-1L)).getModifiedCount()!=1)
                throw new StoreUnavailable();
            if(collection(CONCURRENCY_SLOTS).updateOne(session,and(slotFilter,eq("policyRevision",slot.getLong("policyRevision")),
                    eq("acquiredAt",slot.getDate("acquiredAt"))),combine(set("status","RELEASED"),set("releasedAt",written),
                    set("releasePolicyRevision",revision),set("releaseEvidenceKind",KIND))).getModifiedCount()!=1)throw new StoreUnavailable();
            for(Evidence entry:artifacts){
                Identity id=entry.artifact().identity();
                if(collection(OCCURRENCES).updateOne(session,and(eq("_id",attemptId(id)),exact("organizationId",id.organizationId()),
                        exact("state",STAGED),eq("nativeCiphertext",encrypted(entry.artifact())),
                        eq("nativeCiphertextExpiresAt",Date.from(entry.expiry())),exists("nativeTerminalAt",false)),
                        set("nativeTerminalAt",written)).getModifiedCount()!=1)throw new StoreUnavailable();
            }
            if(collection(ROOTS).updateOne(session,and(eligible,active(lease,written),eq(PLAN,bound),
                    eq("taskOccurrenceCursor",(long)artifacts.size()),eq("concurrencySlotEpoch",epoch),
                    eq("admissionId",root.getString("admissionId"))),combine(set("status",TERMINAL),set("concurrencySlotHeld",false),
                    set("nativeCompletedAt",written),set("updatedAt",written),unset("workerLeaseUntil"),unset("workerOwner")))
                    .getModifiedCount()!=1)throw new StoreUnavailable();
            audit(session,root,lease,last,"NATIVE_MULTI_TERMINAL_RELEASE",written,"ACCEPTED");
            return true;
        });
    }
    private Verified verify(ClientSession session, Lease lease, Identity id, MongoDurableGraphResolver graph,
                            List<Evidence> prior, Instant now, boolean prepared) {
        Date evaluated=Date.from(now);
        Bson filter=and(eligible(lease,id,evaluated),prepared?exact("pendingTaskOccurrenceId",attemptId(id)):exists("pendingTaskOccurrenceId",false),
                prepared||id.ordinal()>0?and(scalar("taskOccurrenceCursor",BsonType.INT64),eq("taskOccurrenceCursor",id.ordinal())):exists("taskOccurrenceCursor",false));
        Document root=collection(ROOTS).find(session,filter).first();
        if(root==null || !admittedAndHeld(session,root,lease))return null;
        List<String> tasks=actualPlan(session,id,graph);
        if(tasks==null)return null;
        Document bound=binding(root,lease,id,tasks);
        if(prepared||id.ordinal()>0){if(!bound.equals(root.get(PLAN)))return null;}
        else if(root.containsKey(PLAN))return null;
        var rows=rows(session,id,tasks.size());
        int expected=prior.size()+(prepared?1:0);
        if(rows.size()!=expected||!allStaged(rows.subList(0,prior.size()),root,lease,id,tasks,prior,evaluated))return null;
        if(prepared && !preparedRow(rows.getLast(),root,lease,id,evaluated))return null;
        return new Verified(root,bound,tasks,rows);
    }
    private List<String> actualPlan(ClientSession session,Identity id,MongoDurableGraphResolver graph){
        var pin=new DurableLinearGraphValidator.Pin(id.organizationId(),id.definitionId(),id.version());
        var snapshot=graph.resolveSnapshotForNativeProof(session,pin).orElse(null);
        if(snapshot==null||!id.snapshotId().equals(snapshot.getId()))return null;
        var plan=DurableLinearGraphValidator.validate(pin,snapshot).orElse(null);
        if(plan==null||plan.orderedTaskIds().size()<2||id.ordinal()>=plan.orderedTaskIds().size()
                ||!id.taskRef().equals(plan.orderedTaskIds().get((int)id.ordinal())))return null;
        return plan.orderedTaskIds();
    }
    private List<Document> rows(ClientSession session,Identity id,int count){
        return collection(OCCURRENCES).find(session,and(eq("organizationId",id.organizationId()),eq("rootExecutionId",id.rootExecutionId())))
                .sort(new Document("ordinal",1)).limit(count+1).into(new ArrayList<Document>());
    }
    private boolean allStaged(List<Document> rows,Document root,Lease lease,Identity current,List<String> tasks,
                              List<Evidence> artifacts,Date now){
        if(rows.size()!=artifacts.size())return false;
        for(int i=0;i<artifacts.size();i++){
            Evidence entry=artifacts.get(i); Identity id=entry.artifact().identity(); Document row=rows.get(i);
            var expected=new Identity(current.organizationId(),current.definitionId(),current.version(),current.snapshotId(),
                    current.rootExecutionId(),tasks.get(i),i,current.wakeGeneration(),current.fence());
            if(!id.equals(expected)||!identityMatches(row,root,lease,id)||!STAGED.equals(row.get("state"))
                    ||(row.containsKey("nativeContinuationFence")&&(!(row.get("nativeContinuationFence") instanceof Long serial)
                    || serial<0L || serial>2L*DurableLinearGraphValidator.MAX_STEPS))
                    ||!(row.get("preparedAt") instanceof Date prepared)||!(row.get("resolvedAt") instanceof Date resolved)
                    ||!(row.get("nativeCiphertextExpiresAt") instanceof Date expiry)||resolved.before(prepared)||resolved.after(now)
                    ||!expiry.after(now)||!expiry.equals(Date.from(entry.expiry()))||Duration.between(resolved.toInstant(),expiry.toInstant()).compareTo(maximumRetention)>0
                    ||encrypted(entry.artifact())==null||!encrypted(entry.artifact()).equals(row.get("nativeCiphertext")))return false;
        }
        return true;
    }
    /** Write-touch prior exact evidence so a concurrent destructive writer conflicts rather than
     * allowing a continuation from a stale snapshot. Actual retention writers still require coordinated policy. */
    private void touchPrior(ClientSession session,List<Evidence> evidence,List<Document> rows) {
        for(int i=0;i<evidence.size();i++) {
            Evidence entry=evidence.get(i); Identity id=entry.artifact().identity(); Document row=rows.get(i);
            Object previous=row.get("nativeContinuationFence");
            Bson fence;
            if(!row.containsKey("nativeContinuationFence")) fence=exists("nativeContinuationFence",false);
            else if(previous instanceof Long value && value>=0L && value<2L*DurableLinearGraphValidator.MAX_STEPS)
                fence=and(scalar("nativeContinuationFence",BsonType.INT64),eq("nativeContinuationFence",value));
            else throw new StoreUnavailable();
            if(collection(OCCURRENCES).updateOne(session,and(eq("_id",attemptId(id)),exact("organizationId",id.organizationId()),
                    exact("state",STAGED),eq("nativeCiphertext",encrypted(entry.artifact())),
                    eq("nativeCiphertextExpiresAt",Date.from(entry.expiry())),fence),
                    inc("nativeContinuationFence",1L)).getModifiedCount()!=1)throw new StoreUnavailable();
        }
    }
    private static boolean preparedRow(Document row,Document root,Lease lease,Identity id,Date now){
        return identityMatches(row,root,lease,id)&&"PREPARED".equals(row.get("state"))
                &&row.get("preparedAt") instanceof Date prepared&&!prepared.after(now)
                &&!row.containsKey("resolvedAt")&&!row.containsKey("nativeCiphertext")&&!row.containsKey("nativeCiphertextExpiresAt");
    }
    private static boolean identityMatches(Document row,Document root,Lease lease,Identity id){
        return identityRow(root,lease,id).entrySet().stream().allMatch(entry->Objects.equals(entry.getValue(),row.get(entry.getKey())))
                &&!row.containsKey("fixtureOperation")&&!row.containsKey("fixtureBooleanResult")
                &&!row.containsKey("fixtureResultClassification")&&!row.containsKey("nativeTerminalAt");
    }
    private static Document identityRow(Document root,Lease lease,Identity id){
        return new Document("_id",attemptId(id)).append("schemaVersion",1).append("organizationId",id.organizationId())
                .append("rootExecutionId",id.rootExecutionId()).append("admissionId",root.getString("admissionId"))
                .append("workflowId",root.getString("workflowId")).append("workflowDefinitionId",id.definitionId())
                .append("workflowVersion",id.version()).append("snapshotId",id.snapshotId()).append("wakeGeneration",id.wakeGeneration())
                .append("workerFence",id.fence()).append("workerOwner",lease.owner()).append("ordinal",id.ordinal())
                .append("taskRef",id.taskRef()).append("nativeEvidenceKind",KIND);
    }
    private static Document binding(Document root,Lease lease,Identity id,List<String> tasks){
        return new Document("schemaVersion",1).append("kind",KIND).append("organizationId",id.organizationId())
                .append("rootExecutionId",id.rootExecutionId()).append("admissionId",root.getString("admissionId"))
                .append("workflowId",root.getString("workflowId")).append("workflowDefinitionId",id.definitionId())
                .append("workflowVersion",id.version()).append("snapshotId",id.snapshotId()).append("taskRefs",tasks)
                .append("wakeGeneration",id.wakeGeneration()).append("workerFence",id.fence()).append("workerOwner",lease.owner())
                .append("slotEpoch",root.getLong("concurrencySlotEpoch"));
    }
    private static Bson rootBindingFilter(Identity id,Document binding){
        return id.ordinal()==0?and(exists(PLAN,false),exists("taskOccurrenceCursor",false))
                :and(eq(PLAN,binding),eq("taskOccurrenceCursor",id.ordinal()));
    }
    private static boolean fresh(List<Evidence> entries,Date now){return entries.stream().allMatch(e->Date.from(e.expiry()).after(now));}
    private static String attemptId(Identity identity){return identity.rootExecutionId()+":"+identity.ordinal();}
    private static Bson exact(String field,String value){return and(scalar(field,BsonType.STRING),eq(field,value));}
    private MongoCollection<Document> collection(String name){return db.getCollection(name);}
    private static Document encrypted(NativeHashResult candidate) {
        var envelope = candidate.envelope();
        if (envelope.formatVersion() != 1 || envelope.ciphertext().length != 80) return null;
        return new Document("formatVersion", 1).append("keyVersion", envelope.keyVersion())
                .append("wrappedDataKey", new Binary(envelope.wrappedDataKey()))
                .append("nonce", new Binary(envelope.nonce())).append("ciphertext", new Binary(envelope.ciphertext()))
                .append("classification", "CLASSIFIED_WORKFLOW_DATA").append("purpose", "WORKFLOW_RECOVERY")
                .append("payloadId", "native-sha256-result-v1");
    }

    private static Bson eligible(Lease lease, Identity identity, Date now) {
        return and(active(lease, now), exact("pool", "PRODUCTION"), exact("workflowDefinitionId", identity.definitionId()),
                scalar("workflowVersion", BsonType.INT32), eq("workflowVersion", identity.version()),
                scalar("workflowId", BsonType.STRING), scalar("admissionId", BsonType.STRING),
                scalar("concurrencySlotHeld", BsonType.BOOLEAN), eq("concurrencySlotHeld", true),
                scalar("concurrencySlotEpoch", BsonType.INT64), gt("concurrencySlotEpoch", 0L),
                exists(FixtureTerminalStore.PLAN, false), exists("fixtureCompletedAt", false),
                exists("pendingTaskFixtureOperation", false), exists("taskOccurrenceBlocked", false));
    }

    private boolean admittedAndHeld(ClientSession session, Document root, Lease lease) {
        String run = lease.intent().executionId(), org = lease.intent().organizationId();
        String admission = root.getString("admissionId");
        if (admission == null || !admission.matches("[0-9a-f]{64}") ||
                !root.getString("workflowId").matches("[A-Za-z0-9_-]{1,128}")) return false;
        if (collection(ADMISSIONS).find(session, and(eq("_id", admission), exact("organizationId", org),
                exact("rootExecutionId", run), exact("workflowId", root.getString("workflowId")),
                exact("workflowDefinitionId", root.getString("workflowDefinitionId")), exact("pool", "PRODUCTION"),
                scalar("workflowVersion", BsonType.INT32), eq("workflowVersion", root.getInteger("workflowVersion"))))
                .projection(new Document("_id", 1)).first() == null) return false;
        long epoch = root.getLong("concurrencySlotEpoch");
        Document slot = collection(CONCURRENCY_SLOTS).find(session, and(eq("_id", run), exact("organizationId", org),
                exact("rootExecutionId", run), exact("status", "HELD"), scalar("schemaVersion", BsonType.INT32),
                eq("schemaVersion", 1), scalar("wakeGeneration", BsonType.INT64), eq("wakeGeneration", 0L),
                scalar("workerFence", BsonType.INT64), eq("workerFence", 1L), scalar("inventoryEpoch", BsonType.INT64),
                eq("inventoryEpoch", epoch), scalar("policyRevision", BsonType.INT64), gt("policyRevision", 0L),
                scalar("acquiredAt", BsonType.DATE_TIME), exists("releasedAt", false),
                exists("releasePolicyRevision", false), exists("releaseEvidenceKind", false))).first();
        if (slot == null) return false;
        return collection(GUARDS).find(session, and(readyConcurrencyGuard(org), eq("concurrencyEpoch", epoch),
                gt("concurrencyInUse", 0L), gte("revision", slot.getLong("policyRevision"))))
                .projection(new Document("_id", 1)).first() != null;
    }

    private void audit(ClientSession session, Document root, Lease lease, Identity identity, String action,
                       Date written, String outcome) {
        String event = UUID.randomUUID().toString(), org = identity.organizationId(), run = identity.rootExecutionId();
        collection(JOURNAL).insertOne(session, new Document("_id", event).append("eventId", event)
                .append("schemaVersion", 1).append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org)
                .append("organizationId", org).append("operationEventKey", action + ":" + attemptId(identity))
                .append("operationId", run).append("correlationId", run).append("domain", "EXECUTION")
                .append("action", action).append("source", "ENGINE").append("producer", "native-multi-proof")
                .append("actorKind", "SERVICE").append("actorRef", lease.owner()).append("resourceType", "TASK_OCCURRENCE")
                .append("resourceId", attemptId(identity)).append("rootRunId", run).append("workflowId", root.getString("workflowId"))
                .append("workflowVersion", identity.version()).append("taskRef", identity.taskRef())
                .append("occurrenceOrdinal", identity.ordinal()).append("wakeGeneration", identity.wakeGeneration())
                .append("workerFence", identity.fence()).append("outcome", outcome).append("evidenceKind", KIND)
                .append("occurredAt", written).append("recordedAt", written));
        collection(DELIVERY).insertOne(session, new Document("_id", event).append("schemaVersion", 1)
                .append("partitionType", "VERIFIED_ORG").append("partitionScopeId", org).append("eventId", event)
                .append("sinkId", "CANONICAL_PROJECTION").append("status", "PENDING").append("dueAt", written)
                .append("attempts", 0L).append("publisherFence", 0L));
    }

    private boolean transaction(AdmissionTransactionRunner.Work<Boolean> work) {
        var result = runner.run(work);
        if (result instanceof AdmissionTransactionRunner.Committed<Boolean> committed) return committed.value();
        throw new StoreUnavailable(); // no retry/re-entry authority after unknown transaction outcome
    }

}
