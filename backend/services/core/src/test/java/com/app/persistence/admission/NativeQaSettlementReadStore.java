package com.app.persistence.admission;

import com.app.common.graph.DurableLinearGraphValidator;
import com.app.persistence.admission.DispatchOutboxStore.Intent;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.bson.types.Binary;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Objects;

import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.app.persistence.admission.WorkerLeaseStore.CONCURRENCY_SLOTS;
import static com.app.persistence.admission.TaskOccurrenceStore.OCCURRENCES;
import static com.mongodb.client.model.Filters.*;

/**
 * Test-scope read-only classifier for an already-committed QA native terminal.
 * Not execution recovery, a production consumer, a key-access permit or an authority
 * to reconstruct native results. Assumes trusted and coordinated database writers.
 * A blocked or unavailable read never authorizes ACK or requeue.
 */
final class NativeQaSettlementReadStore {
    enum Decision { KNOWN_TERMINAL, BLOCKED }
    private static final String KIND = "NATIVE_MULTI_HASH_CIPHERTEXT_PROOF_V1";
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final MongoDurableGraphResolver graph;
    NativeQaSettlementReadStore(MongoClient client,String database,Clock clock,AdmissionTransactionRunner.Limits limits,
                                MongoDurableGraphResolver graph) {
        if(graph==null||!graph.isBoundTo(client,database))throw new IllegalArgumentException("Exact verified resolver required");
        this.graph=graph;
        db=client.getDatabase(database).withReadPreference(ReadPreference.primary()).withReadConcern(ReadConcern.MAJORITY);
        runner=new AdmissionTransactionRunner(client,clock,limits);
    }
    Decision classify(Intent intent) {
        if(intent==null||intent.wakeGeneration()!=0)return Decision.BLOCKED;
        var outcome=runner.run((session,now)->known(session,intent,now));
        return outcome instanceof AdmissionTransactionRunner.Committed<Boolean> committed && committed.value()
                ?Decision.KNOWN_TERMINAL:Decision.BLOCKED;
    }
    private boolean known(ClientSession session,Intent intent,Instant now){
        String org=intent.organizationId(),run=intent.executionId(),intentId=run+":0";
        Document dispatch=db.getCollection(OUTBOX).find(session,and(eq("_id",intentId),eq("organizationId",org))).first();
        if(dispatch==null||!same(dispatch,"_id",intentId,"organizationId",org,"executionId",run,"schemaVersion",1,
                "wakeGeneration",0L,"status","SENT")||!(dispatch.get("sentAt") instanceof Date sent)||sent.toInstant().isAfter(now)
                ||!(dispatch.get("publisherFence") instanceof Long publishFence)||publishFence<1
                ||!(dispatch.get("attempts") instanceof Long attempts)||attempts<1
                ||dispatch.containsKey("publisherOwner")||dispatch.containsKey("leaseUntil"))return false;
        Document root=db.getCollection(ROOTS).find(session,and(eq("_id",run),eq("organizationId",org))).first();
        if(root==null||!same(root,"_id",run,"organizationId",org,"status",NativeMultiResultStore.TERMINAL,
                "concurrencySlotHeld",false,"pool","PRODUCTION","wakeGeneration",0L,"workerFence",1L)
                ||root.containsKey("workerLeaseUntil")||root.containsKey("workerOwner")||root.containsKey("pendingTaskOccurrenceId")
                ||root.containsKey("taskOccurrenceBlocked")||root.containsKey("fixtureTerminalPlan")
                ||!(root.get("nativeCompletedAt") instanceof Date completed)||completed.toInstant().isAfter(now)
                ||!(root.get("concurrencySlotEpoch") instanceof Long epoch)||epoch<1
                ||!(root.get("workflowDefinitionId") instanceof String definition)
                ||!(root.get("workflowVersion") instanceof Integer version)||version<1
                ||!(root.get("workflowId") instanceof String workflow)||!(root.get("admissionId") instanceof String admission)
                ||!(root.get(NativeMultiResultStore.PLAN) instanceof Document plan))return false;
        if(!same(plan,"schemaVersion",1,"kind",KIND,"organizationId",org,"rootExecutionId",run,"admissionId",admission,
                "workflowId",workflow,"workflowDefinitionId",definition,"workflowVersion",version,
                "wakeGeneration",0L,"workerFence",1L,"slotEpoch",epoch)
                ||!(plan.get("snapshotId") instanceof String snapshotId)||!(plan.get("workerOwner") instanceof String owner)
                ||!owner.matches("[A-Za-z0-9_-]{1,128}"))return false;
        var ledger=db.getCollection(ADMISSIONS).find(session,and(eq("_id",admission),eq("organizationId",org))).first();
        if(ledger==null||!same(ledger,"_id",admission,"organizationId",org,"rootExecutionId",run,"workflowId",workflow,
                "workflowDefinitionId",definition,"workflowVersion",version,"pool","PRODUCTION"))return false;
        var pin=new DurableLinearGraphValidator.Pin(org,definition,version);
        var snapshot=graph.resolveSnapshotForNativeProof(session,pin).orElse(null);
        if(snapshot==null||!snapshotId.equals(snapshot.getId()))return false;
        var checked=DurableLinearGraphValidator.validate(pin,snapshot).orElse(null);
        if(checked==null)return false;
        List<String> taskIds=checked.orderedTaskIds();
        if(taskIds.size()<2||!taskIds.equals(plan.get("taskRefs"))||!Long.valueOf(taskIds.size()).equals(root.get("taskOccurrenceCursor")))return false;
        Document slot=db.getCollection(CONCURRENCY_SLOTS).find(session,and(eq("_id",run),eq("organizationId",org))).first();
        if(slot==null||!same(slot,"_id",run,"organizationId",org,"rootExecutionId",run,"schemaVersion",1,"status","RELEASED",
                "wakeGeneration",0L,"workerFence",1L,"inventoryEpoch",epoch,"releasedAt",completed,"releaseEvidenceKind",KIND)
                ||!(slot.get("policyRevision") instanceof Long acquired)||!(slot.get("releasePolicyRevision") instanceof Long released)
                ||acquired<1||released<acquired)return false;
        var rows=db.getCollection(OCCURRENCES).find(session,and(eq("organizationId",org),eq("rootExecutionId",run)))
                .sort(new Document("ordinal",1)).limit(taskIds.size()+1).into(new ArrayList<Document>());
        if(rows.size()!=taskIds.size())return false;
        for(int i=0;i<rows.size();i++){
            Document row=rows.get(i);
            if(!same(row,"_id",run+":"+i,"schemaVersion",1,"organizationId",org,"rootExecutionId",run,"admissionId",admission,
                    "workflowId",workflow,"workflowDefinitionId",definition,"workflowVersion",version,"snapshotId",snapshotId,
                    "wakeGeneration",0L,"workerFence",1L,"workerOwner",owner,"ordinal",(long)i,"taskRef",taskIds.get(i),
                    "nativeEvidenceKind",KIND,"state",NativeMultiResultStore.STAGED,"nativeTerminalAt",completed)
                    ||row.containsKey("fixtureBooleanResult")||row.containsKey("fixtureOperation")||row.containsKey("fixtureResultClassification")
                    ||!(row.get("preparedAt") instanceof Date prepared)||!(row.get("resolvedAt") instanceof Date resolved)
                    ||!(row.get("nativeCiphertextExpiresAt") instanceof Date expiry)||resolved.before(prepared)||completed.before(resolved)
                    ||!expiry.after(completed)||!expiry.toInstant().isAfter(now)
                    ||!(row.get("nativeCiphertext") instanceof Document encrypted)||!validEnvelope(encrypted))return false;
        }
        String last=run+":"+(taskIds.size()-1),action="NATIVE_MULTI_TERMINAL_RELEASE";
        var events=db.getCollection(JOURNAL).find(session,and(eq("organizationId",org),
                eq("operationEventKey",action+":"+last))).limit(2).into(new ArrayList<Document>());
        if(events.size()!=1)return false;
        Document event=events.getFirst();
        if(!(event.get("_id") instanceof String eventId)||!same(event,"eventId",eventId,"schemaVersion",1,
                "partitionType","VERIFIED_ORG","partitionScopeId",org,"organizationId",org,"operationId",run,"correlationId",run,
                "domain","EXECUTION","action",action,"source","ENGINE","producer","native-multi-proof","actorKind","SERVICE",
                "actorRef",owner,"resourceType","TASK_OCCURRENCE","resourceId",last,"rootRunId",run,"workflowId",workflow,
                "workflowVersion",version,"taskRef",taskIds.getLast(),"occurrenceOrdinal",(long)(taskIds.size()-1),
                "wakeGeneration",0L,"workerFence",1L,"outcome","ACCEPTED","evidenceKind",KIND,"occurredAt",completed,"recordedAt",completed))return false;
        Document delivery=db.getCollection(DELIVERY).find(session,and(eq("_id",eventId),eq("partitionScopeId",org))).first();
        return delivery!=null&&same(delivery,"_id",eventId,"schemaVersion",1,"partitionType","VERIFIED_ORG",
                "partitionScopeId",org,"eventId",eventId,"sinkId","CANONICAL_PROJECTION","status","PENDING");
    }
    private static boolean same(Document doc,Object... pairs){
        for(int i=0;i<pairs.length;i+=2)if(!Objects.equals(doc.get((String)pairs[i]),pairs[i+1]))return false;
        return true;
    }
    private static boolean validEnvelope(Document envelope){
        return envelope.size()==8&&same(envelope,"formatVersion",1,"classification","CLASSIFIED_WORKFLOW_DATA",
                "purpose","WORKFLOW_RECOVERY","payloadId","native-sha256-result-v1")
                &&envelope.get("keyVersion") instanceof String key&&key.matches("[A-Za-z0-9_-]{1,128}")
                &&envelope.get("wrappedDataKey") instanceof Binary wrapped&&wrapped.getData().length>0&&wrapped.getData().length<=4096
                &&envelope.get("nonce") instanceof Binary nonce&&nonce.getData().length==12
                &&envelope.get("ciphertext") instanceof Binary ciphertext&&ciphertext.getData().length==80;
    }
}
