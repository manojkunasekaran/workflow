package com.app.persistence.admission;

import com.app.common.graph.DurableLinearGraphValidator.Pin;
import com.app.common.model.dispatch.DispatchPublishPort.Envelope;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.concurrent.TimeUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import static com.app.persistence.admission.AcceptedRootPublication.*;
import static com.app.persistence.admission.AcceptedRootQuotaAccounting.*;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.*;

/** Dormant generation-zero deterministic execution claim. No listener, retry, recovery or effect authority. */
final class NativeExecutionClaimStore {
    static final String SLOTS="execution_concurrency_slots";
    static final String MARKER="native-execution-claim-preparation-v1";
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final Clock clock;
    private final Duration leaseLength;
    private final MongoDurableGraphResolver resolver;
    private final AdmissionHmac hmac;
    private final ScopedSourceWriteFence sourceFence;

    NativeExecutionClaimStore(MongoClient client,String database,Clock clock,
                              AdmissionTransactionRunner.Limits limits,Duration leaseLength,byte[] stableKey) {
        db=Objects.requireNonNull(client).getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        this.clock=Objects.requireNonNull(clock);
        this.leaseLength=Objects.requireNonNull(leaseLength);
        if(leaseLength.compareTo(Duration.ofSeconds(2))<0 || leaseLength.compareTo(Duration.ofMinutes(5))>0)
            throw new IllegalArgumentException("Invalid worker lease");
        runner=new AdmissionTransactionRunner(client,clock,limits);
        hmac=new AdmissionHmac(stableKey);
        sourceFence=new ScopedSourceWriteFence(client,database);
        resolver=MongoDurableGraphResolver.openVerified(client,database,new MongoTemplate(client,database).getConverter(),
                Duration.ofSeconds(5)).orElseThrow(Unavailable::new);
    }

    record Lease(String organizationId,String executionId,Pin pin,List<String> taskIds,
                 String owner,long fence,long attempt,Instant expiresAt) {
        Lease { taskIds=List.copyOf(taskIds); }
        @Override public String toString(){return "NativeExecutionLease[redacted]";}
    }
    static final class Unavailable extends RuntimeException {
        Unavailable(){super("Native execution claim unavailable");}
    }
    static Document preparationMarker() {
        return new Document("_id",MARKER).append("state","PREPARATION_SCHEMA").append("schemaVersion",1)
                .append("slots",SLOTS);
    }

    /**
     * Only a confirmed routed generation-zero envelope may be used by a trusted internal caller.
     * Tenant, exact immutable pin, graph order, quota authority and slot are database-derived.
     * No claim before SENT; an ambiguous publisher or claim does not grant execution authority.
     */
    Optional<Lease> claim(Envelope envelope,String owner) {
        Objects.requireNonNull(envelope);
        if(!opaque(owner))throw new IllegalArgumentException("Invalid worker owner");
        if(envelope.wakeGeneration()!=0 || !uuid(envelope.executionId())) return Optional.empty();
        String executionId=envelope.executionId();
        // Outside transaction: Mongo listIndexes requires this; deployment freezes DDL.
        requireIndexes();
        var result=runner.run((session,now)->{
            var markers=db.getCollection(SCHEMA);
            if(!AcceptedRootPublication.preparationMarker().equals(markers.find(session,eq("_id",AcceptedRootPublication.MARKER)).first())
                    || !DispatchOutboxStore.preparationMarker().equals(markers.find(session,eq("_id",DispatchOutboxStore.MARKER)).first())
                    || !preparationMarker().equals(markers.find(session,eq("_id",MARKER)).first())) throw new Unavailable();
            var roots=db.getCollection(ROOTS);
            Document root=roots.find(session,eq("_id",executionId)).first();
            if(root==null || !"QUEUED".equals(root.get("status")) || !"ASYNC".equals(root.get("executionType"))
                    || !"MANUAL".equals(root.get("triggeredBy")) || !"PRODUCTION".equals(root.get("pool"))
                    || !Long.valueOf(0).equals(root.get("wakeGeneration")) || !Long.valueOf(0).equals(root.get("workerFence"))
                    || root.containsKey("workerOwner") || root.containsKey("workerLeaseUntil")
                    || root.containsKey("workerAttempt") || root.containsKey("nativeTaskIds")
                    || root.containsKey("concurrencySlotHeld") || root.containsKey("concurrencySlotEpoch")
                    || root.get("targetTaskId")!=null || !(root.get("organizationId") instanceof String org) || !opaque(org)
                    || !(root.get("workflowId") instanceof String workflow) || !opaque(workflow)
                    || !workflow.equals(root.get("workflowDefinitionId"))
                    || !(root.get("workflowVersion") instanceof Integer version) || version<1
                    || !(root.get("admissionId") instanceof String admission) || !admission.matches("[0-9a-f]{64}"))
                return Optional.<Lease>empty();
            var ledger=db.getCollection(ADMISSIONS).find(session,eq("_id",admission)).first();
            if(ledger==null || !org.equals(ledger.get("organizationId")) || !executionId.equals(ledger.get("rootExecutionId"))
                    || !workflow.equals(ledger.get("workflowId")) || !workflow.equals(ledger.get("workflowDefinitionId"))
                    || !Integer.valueOf(version).equals(ledger.get("workflowVersion")) || !"PRODUCTION".equals(ledger.get("pool"))
                    || !"MANUAL_V1".equals(ledger.get("originNamespace")) || !"CHARGED".equals(ledger.get("quotaState"))
                    || !Integer.valueOf(1).equals(ledger.get("quotaAccountingProtocol"))
                    || !(ledger.get("quotaChargedAt") instanceof Date) || !(ledger.get("eventId") instanceof String acceptedEvent)
                    || !uuid(acceptedEvent) || !(ledger.get("policyRevision") instanceof Long policyRevision) || policyRevision<1
                    || !(ledger.get("actorRef") instanceof String actor) || !actor.matches("[0-9a-f]{24}")
                    || !actor.equals(root.get("createdBy"))) return Optional.<Lease>empty();
            var event=db.getCollection(JOURNAL).find(session,eq("_id",acceptedEvent)).first();
            if(event==null || !acceptedEvent.equals(event.get("eventId"))
                    || !hmac.digest("accepted-event-v1",admission).equals(event.get("operationEventKey"))
                    || !org.equals(event.get("organizationId")) || !org.equals(event.get("partitionScopeId"))
                    || !"VERIFIED_ORG".equals(event.get("partitionType")) || !"ROOT_ADMISSION".equals(event.get("action"))
                    || !"ACCEPTED".equals(event.get("outcome")) || !actor.equals(event.get("actorRef"))
                    || !executionId.equals(event.get("rootRunId")) || !workflow.equals(event.get("workflowId"))
                    || !Integer.valueOf(version).equals(event.get("workflowVersion"))
                    || !Long.valueOf(0).equals(event.get("wakeGeneration")) || !policyRevision.equals(event.get("policyVersion")))
                return Optional.<Lease>empty();
            var initialDelivery=db.getCollection(DELIVERY).find(session,eq("_id",acceptedEvent)).first();
            if(initialDelivery==null || !acceptedEvent.equals(initialDelivery.get("eventId"))
                    || !"CANONICAL_PROJECTION".equals(initialDelivery.get("sinkId"))
                    || !org.equals(initialDelivery.get("partitionScopeId"))
                    || !"VERIFIED_ORG".equals(initialDelivery.get("partitionType"))) return Optional.<Lease>empty();
            var dispatch=db.getCollection(DISPATCH).find(session,eq("_id",envelope.intentId())).first();
            Date time=Date.from(now);
            if(dispatch==null || !org.equals(dispatch.get("organizationId")) || !executionId.equals(dispatch.get("executionId"))
                    || !Integer.valueOf(1).equals(dispatch.get("schemaVersion")) || !Long.valueOf(0).equals(dispatch.get("wakeGeneration"))
                    || !"SENT".equals(dispatch.get("status")) || !(dispatch.get("dueAt") instanceof Date due) || due.after(time)
                    || !(dispatch.get("sentAt") instanceof Date sent) || sent.after(time) || sent.before(due)
                    || !(dispatch.get("attempts") instanceof Long attempt) || attempt<1
                    || !(dispatch.get("publisherFence") instanceof Long fence) || fence<1
                    || dispatch.containsKey("publisherOwner") || dispatch.containsKey("leaseUntil")) return Optional.<Lease>empty();
            var pin=new Pin(org,workflow,version);
            var plan=resolver.resolve(session,pin);
            if(plan.isEmpty())return Optional.<Lease>empty();
            var guards=db.getCollection(GUARDS);
            var guard=guards.find(session,eq("_id",org)).first();
            if(guard==null || !org.equals(guard.get("organizationId")) || !"ACTIVE".equals(guard.get("state"))
                    || !Integer.valueOf(1).equals(guard.get("quotaAccountingProtocol")) || !Boolean.TRUE.equals(guard.get("continuityReady"))
                    || !"READY".equals(guard.get("concurrencyState")) || guard.containsKey("stagedTransition")
                    || guard.containsKey("pendingEntitlement") || !(guard.get("revision") instanceof Long revision) || revision<1 || revision<policyRevision || revision==Long.MAX_VALUE
                    || !(guard.get("concurrencyEpoch") instanceof Long epoch) || epoch<1
                    || !(guard.get("concurrencyCap") instanceof Long cap) || cap<1
                    || !(guard.get("concurrencyInUse") instanceof Long inUse) || inUse<0 || inUse>=cap)
                return Optional.<Lease>empty();
            var slots=db.getCollection(SLOTS);
            if(slots.find(session,eq("_id",executionId)).first()!=null) return Optional.<Lease>empty();
            // This coordinates source changes after admission; it does not reauthorize the actor or cancel admitted work.
            sourceFence.fenceExecutionClaim(session,new ObjectId(actor),org);
            require(guards.updateOne(session,and(eq("_id",org),eq("revision",revision),eq("concurrencyEpoch",epoch),eq("concurrencyInUse",inUse),eq("concurrencyCap",cap)),inc("concurrencyInUse",1L)).getModifiedCount()==1L);
            slots.insertOne(session,new Document("_id",executionId).append("schemaVersion",1).append("organizationId",org)
                    .append("rootExecutionId",executionId).append("wakeGeneration",0L).append("workerFence",1L)
                    .append("workerAttempt",1L).append("status","HELD").append("policyRevision",revision)
                    .append("inventoryEpoch",epoch).append("acquiredAt",time));
            Date expiry=Date.from(now.plus(leaseLength));
            var tasks=plan.orElseThrow().orderedTaskIds();
            require(roots.updateOne(session,and(eq("_id",executionId),eq("organizationId",org),eq("status","QUEUED"),eq("workerFence",0L),eq("wakeGeneration",0L)),combine(set("status","RUNNING"),set("workerOwner",owner),
                    set("workerLeaseUntil",expiry),set("workerFence",1L),set("workerAttempt",1L),
                    set("nativeTaskIds",tasks),set("concurrencySlotHeld",true),set("concurrencySlotEpoch",epoch),
                    set("updatedAt",time))).getModifiedCount()==1L);
            String eventId=UUID.randomUUID().toString();
            db.getCollection(JOURNAL).insertOne(session,new Document("_id",eventId).append("eventId",eventId)
                    .append("schemaVersion",1).append("partitionType","VERIFIED_ORG").append("partitionScopeId",org)
                    .append("organizationId",org).append("operationEventKey",hmac.digest("native-worker-claim-event-v1",org,executionId,"0","1"))
                    .append("operationId",executionId).append("correlationId",executionId).append("domain","EXECUTION")
                    .append("action","WORKER_CLAIM").append("source","ENGINE").append("producer","native-worker")
                    .append("actorKind","SERVICE").append("actorRef",owner).append("resourceType","WORKFLOW_EXECUTION")
                    .append("resourceId",executionId).append("rootRunId",executionId).append("workflowId",workflow)
                    .append("workflowVersion",version).append("wakeGeneration",0L).append("workerFence",1L)
                    .append("workerAttempt",1L).append("outcome","ACCEPTED").append("policyVersion",revision)
                    .append("occurredAt",time).append("recordedAt",time));
            db.getCollection(DELIVERY).insertOne(session,new Document("_id",eventId).append("schemaVersion",1)
                    .append("partitionType","VERIFIED_ORG").append("partitionScopeId",org).append("eventId",eventId)
                    .append("sinkId","CANONICAL_PROJECTION").append("status","PENDING").append("dueAt",time)
                    .append("attempts",0L).append("publisherFence",0L));
            return Optional.of(new Lease(org,executionId,pin,tasks,owner,1L,1L,expiry.toInstant()));
        });
        if(result instanceof AdmissionTransactionRunner.Committed<Optional<Lease>> committed)
            return committed.value().filter(lease->lease.expiresAt().isAfter(clock.instant()));
        throw new Unavailable();
    }

    private void requireIndexes() {
        try {
            requireUniqueIndex(JOURNAL,EVENT_INDEX,new Document("partitionType",1).append("partitionScopeId",1).append("operationEventKey",1));
            requireUniqueIndex(JOURNAL,"eventId_1",new Document("eventId",1));
            requireUniqueIndex(DELIVERY,DELIVERY_INDEX,new Document("partitionType",1).append("partitionScopeId",1).append("eventId",1).append("sinkId",1));
            requireUniqueIndex(DISPATCH,DISPATCH_INDEX,new Document("executionId",1).append("wakeGeneration",1));
        } catch(RuntimeException unavailable) { throw new Unavailable(); }
    }

    private void requireUniqueIndex(String collection,String name,Document keys) {
        int seen=0,matching=0;
        try(var cursor=db.getCollection(collection).listIndexes().maxTime(5,TimeUnit.SECONDS).iterator()) {
            while(cursor.hasNext()) {
                var row=cursor.next();
                require(++seen<=64);
                if(!name.equals(row.get("name")))continue;
                require(row.get("key") instanceof Document actual
                        && new ArrayList<>(keys.entrySet()).equals(new ArrayList<>(actual.entrySet()))
                        && Boolean.TRUE.equals(row.get("unique")) && !Boolean.TRUE.equals(row.get("sparse"))
                        && !Boolean.TRUE.equals(row.get("hidden")) && !row.containsKey("partialFilterExpression")
                        && !row.containsKey("expireAfterSeconds") && (!row.containsKey("collation")
                        || (row.get("collation") instanceof Document collation && "simple".equals(collation.get("locale")))));
                matching++;
            }
        }
        require(matching==1);
    }

    private static boolean uuid(String value){return value!=null && value.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");}
    private static boolean opaque(String value){return value!=null && value.matches("[A-Za-z0-9_-]{1,128}");}
    private static void require(boolean valid){if(!valid)throw new Unavailable();}
}
