package com.app.persistence.admission;

import com.app.common.constant.ExecutionProtocol;
import com.app.common.graph.DurableLinearGraphValidator;
import com.app.common.graph.DurableLinearGraphValidator.Pin;
import com.app.common.entity.WorkflowVersion;
import com.app.common.model.task.parameters.DataTransformTaskParameters;
import com.app.common.util.DataTransformUtils;
import com.app.crypto.payload.ClassifiedPayloadProtection;
import com.app.common.model.dispatch.DispatchPublishPort.Envelope;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import org.bson.BsonType;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.bson.types.Binary;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Set;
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
    static final String MARKER="native-execution-claim-preparation-v2";
    static final String RESULTS="native_execution_results";
    static final String RESULT_INDEX="native_result_root_attempt_ordinal_unique";
    static final String TERMINAL_MARKER="native-execution-terminal-preparation-v2";
    private static final Duration CONFIRM_HANDOFF_LIMIT=Duration.ofSeconds(30);
    private static final String LEGACY_CLAIM_MARKER="native-execution-claim-preparation-v1";
    private static final String LEGACY_TERMINAL_MARKER="native-execution-terminal-preparation-v1";
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final Clock clock;
    private final Duration leaseLength;
    private final MongoDurableGraphResolver resolver;
    private final AdmissionHmac hmac;
    private final ScopedSourceWriteFence sourceFence;

    NativeExecutionClaimStore(MongoClient client,String database,Clock clock,
                              AdmissionTransactionRunner.Limits limits,Duration leaseLength,byte[] stableKey) {
        this(new AdmissionHmac(stableKey),client,database,clock,limits,leaseLength);
    }

    NativeExecutionClaimStore(AdmissionHmac sharedHmac,MongoClient client,String database,Clock clock,
                              AdmissionTransactionRunner.Limits limits,Duration leaseLength) {
        db=Objects.requireNonNull(client).getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        this.clock=Objects.requireNonNull(clock);
        this.leaseLength=Objects.requireNonNull(leaseLength);
        if(leaseLength.compareTo(Duration.ofSeconds(2))<0 || leaseLength.compareTo(Duration.ofMinutes(5))>0)
            throw new IllegalArgumentException("Invalid worker lease");
        runner=new AdmissionTransactionRunner(client,clock,limits);
        hmac=Objects.requireNonNull(sharedHmac);
        sourceFence=new ScopedSourceWriteFence(client,database);
        resolver=MongoDurableGraphResolver.openVerified(client,database,new MongoTemplate(client,database).getConverter(),
                Duration.ofSeconds(5)).orElseThrow(Unavailable::new);
    }

    record Lease(String organizationId,String executionId,Pin pin,List<String> taskIds,
                 String owner,long fence,long attempt,Instant expiresAt,String payloadKeyVersion,String payloadKeyBinding) {
        Lease { taskIds=List.copyOf(taskIds); }
        @Override public String toString(){return "NativeExecutionLease[redacted]";}
    }
    static final class Unavailable extends RuntimeException {
        Unavailable(){super("Native execution claim unavailable");}
    }
    static Document preparationMarker() {
        return new Document("_id",MARKER).append("state","PREPARATION_SCHEMA").append("schemaVersion",2)
                .append("slots",SLOTS).append("payloadKeyProtocol","MOUNTED_CONTEXT_PIN_V1")
                .append("admittedGraphProtocol",NativeGraphBinding.SCHEMA);
    }

    sealed interface DeliveryClaim permits Claimed, AwaitingPublisher, Denied {}
    record Claimed(Lease lease) implements DeliveryClaim {}
    record AwaitingPublisher(String organizationId,String executionId,long fence,long attempt,
                             String owner,Instant dueAt,Instant expiresAt) implements DeliveryClaim {
        @Override public String toString(){return "NativePublisherHandoff[redacted]";}
    }
    enum Denied implements DeliveryClaim { NO_AUTHORITY }
    enum HandoffState { PUBLISHING, SENT, STOP }

    Optional<Lease> claim(Envelope envelope,String owner,ClassifiedPayloadProtection protection) {
        return claimForDelivery(envelope,owner,protection,null) instanceof Claimed won
                ? Optional.of(won.lease()) : Optional.empty();
    }

    /**
     * Only confirmed routed generation-zero delivery can grant a worker lease.
     * PUBLISHING may return a read-only handoff for the exact managed, fenced
     * dispatch after validating the root, audit, graph, guard and mounted key.
     * A follow-up claim must revalidate all authority including that exact SENT.
     */
    DeliveryClaim claimForDelivery(Envelope envelope,String owner,ClassifiedPayloadProtection protection,
                                   AwaitingPublisher expected) {
        Objects.requireNonNull(envelope);
        Objects.requireNonNull(protection);
        if(!opaque(owner))throw new IllegalArgumentException("Invalid worker owner");
        if(!nativeEnvelope(envelope)) return Denied.NO_AUTHORITY;
        String executionId=envelope.executionId();
        // Outside transaction: Mongo listIndexes requires this; deployment freezes DDL.
        requireIndexes();
        requireResultCollection();
        var result=runner.<DeliveryClaim>run((session,now)->{
            if(!nativeMarkersReady(session))throw new Unavailable();
            var roots=db.getCollection(ROOTS);
            Document root=roots.find(session,eq("_id",executionId)).first();
            if(root==null || !ExecutionProtocol.NATIVE_DURABLE_V1.equals(root.get(ExecutionProtocol.FIELD))
                    || !"QUEUED".equals(root.get("status")) || !"ASYNC".equals(root.get("executionType"))
                    || !"MANUAL".equals(root.get("triggeredBy")) || !"PRODUCTION".equals(root.get("pool"))
                    || !Long.valueOf(0).equals(root.get("wakeGeneration")) || !Long.valueOf(0).equals(root.get("workerFence"))
                    || root.containsKey("workerOwner") || root.containsKey("workerLeaseUntil")
                    || root.containsKey("workerAttempt") || root.containsKey("nativeTaskIds")
                    || root.containsKey("nativeSnapshotId") || root.containsKey("nativeSourceDigest")
                    || root.containsKey("nativePayloadKeyVersion") || root.containsKey("nativePayloadKeyBinding")
                    || root.containsKey("nativeAttemptState") || root.containsKey("nativeTerminalEvidenceDigest")
                    || root.containsKey("nativeTerminalOwner") || root.containsKey("nativeTerminalPolicyRevision")
                    || root.containsKey("concurrencySlotHeld") || root.containsKey("concurrencySlotEpoch")
                    || root.get("targetTaskId")!=null || !(root.get("organizationId") instanceof String org) || !opaque(org)
                    || !(root.get("workflowId") instanceof String workflow) || !opaque(workflow)
                    || !workflow.equals(root.get("workflowDefinitionId"))
                    || !(root.get("workflowVersion") instanceof Integer version) || version<1
                    || !(root.get("admissionId") instanceof String admission) || !admission.matches("[0-9a-f]{64}"))
                return Denied.NO_AUTHORITY;
            var ledger=db.getCollection(ADMISSIONS).find(session,eq("_id",admission)).first();
            if(ledger==null || !org.equals(ledger.get("organizationId")) || !executionId.equals(ledger.get("rootExecutionId"))
                    || !workflow.equals(ledger.get("workflowId")) || !workflow.equals(ledger.get("workflowDefinitionId"))
                    || !Integer.valueOf(version).equals(ledger.get("workflowVersion")) || !"PRODUCTION".equals(ledger.get("pool"))
                    || !"MANUAL_V1".equals(ledger.get("originNamespace")) || !"CHARGED".equals(ledger.get("quotaState"))
                    || !Integer.valueOf(1).equals(ledger.get("quotaAccountingProtocol"))
                    || !(ledger.get("quotaChargedAt") instanceof Date) || !(ledger.get("eventId") instanceof String acceptedEvent)
                    || !uuid(acceptedEvent) || !(ledger.get("policyRevision") instanceof Long policyRevision) || policyRevision<1
                    || !(ledger.get("entitlementRevision") instanceof Long entitlementRevision) || entitlementRevision<1
                    || !(ledger.get("actorRef") instanceof String actor) || !actor.matches("[0-9a-f]{24}")
                    || !actor.equals(root.get("createdBy"))) return Denied.NO_AUTHORITY;
            var event=db.getCollection(JOURNAL).find(session,eq("_id",acceptedEvent)).first();
            if(event==null || !acceptedEvent.equals(event.get("eventId"))
                    || !hmac.digest("accepted-event-v1",admission).equals(event.get("operationEventKey"))
                    || !org.equals(event.get("organizationId")) || !org.equals(event.get("partitionScopeId"))
                    || !"VERIFIED_ORG".equals(event.get("partitionType")) || !"ROOT_ADMISSION".equals(event.get("action"))
                    || !"ACCEPTED".equals(event.get("outcome")) || !actor.equals(event.get("actorRef"))
                    || !executionId.equals(event.get("rootRunId")) || !workflow.equals(event.get("workflowId"))
                    || !Integer.valueOf(version).equals(event.get("workflowVersion"))
                    || !Long.valueOf(0).equals(event.get("wakeGeneration")) || !policyRevision.equals(event.get("policyVersion"))
                    || !entitlementRevision.equals(event.get("entitlementVersion")))
                return Denied.NO_AUTHORITY;
            var admittedGraph=NativeGraphBinding.readPair(root,ledger).orElse(null);
            if(admittedGraph==null || !admittedGraph.matches(event))return Denied.NO_AUTHORITY;
            var initialDelivery=db.getCollection(DELIVERY).find(session,eq("_id",acceptedEvent)).first();
            if(initialDelivery==null || !acceptedEvent.equals(initialDelivery.get("eventId"))
                    || !"CANONICAL_PROJECTION".equals(initialDelivery.get("sinkId"))
                    || !org.equals(initialDelivery.get("partitionScopeId"))
                    || !"VERIFIED_ORG".equals(initialDelivery.get("partitionType"))) return Denied.NO_AUTHORITY;
            var dispatch=db.getCollection(DISPATCH).find(session,eq("_id",envelope.intentId())).first();
            Date time=Date.from(now);
            Date observed=Date.from(clock.instant());
            if(!dispatchIdentity(dispatch,envelope,org,observed))return Denied.NO_AUTHORITY;
            var awaiting=activePublisher(dispatch,envelope,org,observed);
            if(awaiting!=null) {
                if(expected!=null || !hmac.usesManagedProvider())return Denied.NO_AUTHORITY;
            } else if(!confirmedDispatch(dispatch,envelope,org,observed,expected))return Denied.NO_AUTHORITY;
            var pin=new Pin(org,workflow,version);
            var snapshot=resolver.resolveSnapshot(session,pin).orElse(null);
            var plan=DurableLinearGraphValidator.validate(pin,snapshot);
            if(plan.isEmpty())return Denied.NO_AUTHORITY;
            String sourceDigest=sourceDigest(pin,snapshot);
            // A graph that is still compatible but different from the one
            // actually charged is NOT a claimable execution.
            if(!admittedGraph.snapshotId().equals(snapshot.getId()) || !admittedGraph.digest().equals(sourceDigest))
                return Denied.NO_AUTHORITY;
            var guards=db.getCollection(GUARDS);
            var guard=guards.find(session,eq("_id",org)).first();
            if(guard==null || !org.equals(guard.get("organizationId")) || !"ACTIVE".equals(guard.get("state"))
                    || !Integer.valueOf(1).equals(guard.get("quotaAccountingProtocol")) || !Boolean.TRUE.equals(guard.get("continuityReady"))
                    || !"READY".equals(guard.get("concurrencyState")) || guard.containsKey("stagedTransition")
                    || guard.containsKey("pendingEntitlement") || !(guard.get("revision") instanceof Long revision) || revision<1 || revision<policyRevision || revision==Long.MAX_VALUE
                    || !(guard.get("entitlementRevision") instanceof Long currentEntitlement) || currentEntitlement<entitlementRevision
                    || !(guard.get("concurrencyEpoch") instanceof Long epoch) || epoch<1
                    || !(guard.get("concurrencyCap") instanceof Long cap) || cap<1
                    || !(guard.get("concurrencyInUse") instanceof Long inUse) || inUse<0 || inUse>=cap)
                return Denied.NO_AUTHORITY;
            var slots=db.getCollection(SLOTS);
            if(slots.find(session,eq("_id",executionId)).first()!=null) return Denied.NO_AUTHORITY;
            Date expiry=Date.from(now.plus(leaseLength));
            var tasks=plan.orElseThrow().orderedTaskIds();
            // Pure local mounted-key inventory check for the exact database-derived graph and
            // ordinal identities, BEFORE any source fence, slot, audit or root mutation.
            var keyPin=payloadKeyPin(protection,org,executionId,pin,tasks,1L,1L,sourceDigest);
            if(keyPin.isEmpty())return Denied.NO_AUTHORITY;
            if(awaiting!=null) {
                sourceFence.verifyExecutionClaimReady(session,new ObjectId(actor),org);
                // No source fence write, slot, claim/audit or effect on a pre-confirm delivery.
                return awaiting;
            }
            var selected=keyPin.orElseThrow();
            var lease=new Lease(org,executionId,pin,tasks,owner,1L,1L,expiry.toInstant(),selected.version(),selected.binding());
            // This coordinates source changes after admission; it does not reauthorize the actor or cancel admitted work.
            sourceFence.fenceExecutionClaim(session,new ObjectId(actor),org);
            require(guards.updateOne(session,and(eq("_id",org),eq("revision",revision),eq("concurrencyEpoch",epoch),eq("concurrencyInUse",inUse),eq("concurrencyCap",cap)),inc("concurrencyInUse",1L)).getModifiedCount()==1L);
            slots.insertOne(session,new Document("_id",executionId).append("schemaVersion",1).append("organizationId",org)
                    .append("rootExecutionId",executionId).append("wakeGeneration",0L).append("workerFence",1L)
                    .append("workerAttempt",1L).append("status","HELD").append("policyRevision",revision)
                    .append("nativePayloadKeyVersion",lease.payloadKeyVersion()).append("nativePayloadKeyBinding",lease.payloadKeyBinding())
                    .append("inventoryEpoch",epoch).append("acquiredAt",time));
            require(roots.updateOne(session,and(eq("_id",executionId),nativeRootProtocol(),eq("organizationId",org),eq("status","QUEUED"),eq("workerFence",0L),eq("wakeGeneration",0L)),combine(set("status","RUNNING"),set("workerOwner",owner),
                    set("workerLeaseUntil",expiry),set("workerFence",1L),set("workerAttempt",1L),
                    set("nativeTaskIds",tasks),set("nativeSnapshotId",snapshot.getId()),set("nativeSourceDigest",sourceDigest),
                    set("nativePayloadKeyVersion",lease.payloadKeyVersion()),set("nativePayloadKeyBinding",lease.payloadKeyBinding()),
                    set("nativeAttemptState","CLAIMED"),set("concurrencySlotHeld",true),set("concurrencySlotEpoch",epoch),
                    set("updatedAt",time))).getModifiedCount()==1L);
            String eventId=UUID.randomUUID().toString();
            db.getCollection(JOURNAL).insertOne(session,new Document("_id",eventId).append("eventId",eventId)
                    .append("schemaVersion",1).append("partitionType","VERIFIED_ORG").append("partitionScopeId",org)
                    .append("organizationId",org).append("operationEventKey",nativeEventKey("native-worker-claim-event-v2",lease))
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
            return new Claimed(lease);
        });
        if(result instanceof AdmissionTransactionRunner.Committed<DeliveryClaim> committed) {
            var decision=committed.value();
            return decision instanceof Claimed won && !won.lease().expiresAt().isAfter(clock.instant())
                    ? Denied.NO_AUTHORITY : decision;
        }
        throw new Unavailable();
    }

    long publisherHandoffRemainingNanos(AwaitingPublisher awaiting) {
        var remaining=Duration.between(clock.instant(),awaiting.expiresAt());
        if(remaining.isNegative())return 0;
        return (remaining.compareTo(CONFIRM_HANDOFF_LIMIT)>0 ? CONFIRM_HANDOFF_LIMIT : remaining).toNanos();
    }

    /** Primary/majority, single exact point read. No transaction is retained between checks. */
    HandoffState checkPublisherHandoff(Envelope envelope,AwaitingPublisher expected,long maxReadMillis) {
        if(!nativeEnvelope(envelope) || expected==null || !envelope.executionId().equals(expected.executionId())
                || maxReadMillis<1 || maxReadMillis>1_000 || !expected.expiresAt().isAfter(clock.instant()))
            return HandoffState.STOP;
        var dispatch=db.getCollection(DISPATCH).find(and(eq("_id",envelope.intentId()),
                        eq("organizationId",expected.organizationId()))).hintString("_id_")
                .maxTime(maxReadMillis,TimeUnit.MILLISECONDS).first();
        Date observed=Date.from(clock.instant());
        if(!dispatchIdentity(dispatch,envelope,expected.organizationId(),observed))return HandoffState.STOP;
        if(expected.equals(activePublisher(dispatch,envelope,expected.organizationId(),observed)))
            return HandoffState.PUBLISHING;
        return confirmedDispatch(dispatch,envelope,expected.organizationId(),observed,expected)
                ? HandoffState.SENT : HandoffState.STOP;
    }

    private static boolean nativeEnvelope(Envelope envelope) {
        return envelope!=null && envelope.schemaVersion()==1 && envelope.wakeGeneration()==0
                && uuid(envelope.executionId()) && (envelope.executionId()+":0").equals(envelope.intentId());
    }

    private static boolean dispatchIdentity(Document row,Envelope envelope,String org,Date observed) {
        return row!=null && envelope.intentId().equals(row.get("_id"))
                && org.equals(row.get("organizationId")) && envelope.executionId().equals(row.get("executionId"))
                && Integer.valueOf(1).equals(row.get("schemaVersion")) && Long.valueOf(0).equals(row.get("wakeGeneration"))
                && row.get("dueAt") instanceof Date due && !due.after(observed)
                && row.get("attempts") instanceof Long attempt && attempt>0
                && row.get("publisherFence") instanceof Long fence && fence>0;
    }

    private static AwaitingPublisher activePublisher(Document row,Envelope envelope,String org,Date observed) {
        if(!"PUBLISHING".equals(row.get("status")) || row.containsKey("sentAt") || row.containsKey("lastReason")
                || row.containsKey("blockedAt") || !(row.get("publisherOwner") instanceof String owner) || !opaque(owner)
                || !(row.get("leaseUntil") instanceof Date expiry) || !expiry.after(observed)
                || expiry.toInstant().isAfter(observed.toInstant().plus(Duration.ofMinutes(5))))
            return null;
        return new AwaitingPublisher(org,envelope.executionId(),row.getLong("publisherFence"),row.getLong("attempts"),
                owner,row.getDate("dueAt").toInstant(),expiry.toInstant());
    }

    private static boolean confirmedDispatch(Document row,Envelope envelope,String org,Date observed,AwaitingPublisher expected) {
        if(!"SENT".equals(row.get("status")) || !(row.get("sentAt") instanceof Date sent) || sent.after(observed)
                || sent.before(row.getDate("dueAt")) || row.containsKey("publisherOwner") || row.containsKey("leaseUntil")
                || row.containsKey("lastReason") || row.containsKey("blockedAt"))return false;
        return expected==null || (expected.organizationId().equals(org) && expected.executionId().equals(envelope.executionId())
                && expected.expiresAt().isAfter(observed.toInstant()) && expected.expiresAt().isAfter(sent.toInstant())
                && expected.dueAt().equals(row.getDate("dueAt").toInstant())
                && expected.fence()==row.getLong("publisherFence") && expected.attempt()==row.getLong("attempts"));
    }

    enum CompletionOutcome { COMPLETED, NOT_ELIGIBLE, RECONCILIATION_REQUIRED }

    static Document terminalPreparationMarker() {
        return new Document("_id",TERMINAL_MARKER).append("state","PREPARATION_SCHEMA").append("schemaVersion",2)
                .append("results",RESULTS).append("resultIdentityIndex",RESULT_INDEX)
                .append("payloadKeyProtocol","MOUNTED_CONTEXT_PIN_V1")
                .append("admittedGraphProtocol",NativeGraphBinding.SCHEMA);
    }

    private String sourceDigest(Pin pin,WorkflowVersion snapshot) {
        return NativeGraphBinding.fromSnapshot(hmac,pin,snapshot).orElseThrow(Unavailable::new).digest();
    }

    private record Prepared(WorkflowVersion snapshot,String digest,String admittedActor,String admissionId,long slotEpoch,long policyRevision) {
        @Override public String toString(){return "NativePrepared[redacted]";}
    }

    /**
     * Executes only the closed native deterministic subset. A durable prepare fence is
     * required before any computation; no external connector/tool side effects or ACK.
     * Actual classified seals occur OUTSIDE the replayable database callback.
     * Any ambiguous preparation, key error or commit outcome leaves the held slot
     * for reconciliation. No retry, re-execution or successful duplicate response.
     */
    CompletionOutcome complete(Lease lease,ClassifiedPayloadProtection protection,Duration resultRetention) {
        Objects.requireNonNull(lease); Objects.requireNonNull(protection);
        if(resultRetention==null || resultRetention.compareTo(Duration.ofSeconds(1))<0
                || resultRetention.compareTo(Duration.ofHours(24))>0)throw new IllegalArgumentException("Invalid result retention");
        final String invocation=UUID.randomUUID().toString();
        try {
            requireIndexes();
            requireResultCollection();
            var prepared=runner.run((session,now)->{
                var exact=readAttempt(session,lease,now,"CLAIMED",null);
                if(exact.isEmpty())return Optional.<Prepared>empty();
                var state=exact.orElseThrow();
                // No stale/relabeled/replaced active KEK can move CLAIMED to EFFECT_PREPARED.
                var current=payloadKeyPin(protection,lease.organizationId(),lease.executionId(),lease.pin(),
                        lease.taskIds(),lease.fence(),lease.attempt(),state.digest());
                if(current.isEmpty() || !lease.payloadKeyVersion().equals(current.orElseThrow().version())
                        || !constantDigestEquals(lease.payloadKeyBinding(),current.orElseThrow().binding()))
                    return Optional.<Prepared>empty();
                if(db.getCollection(RESULTS).find(session,eq("rootExecutionId",lease.executionId()))
                        .hintString(RESULT_INDEX).limit(1).first()!=null)return Optional.<Prepared>empty();
                Date written=Date.from(clock.instant());
                if(!lease.expiresAt().isAfter(written.toInstant()))return Optional.<Prepared>empty();
                sourceFence.fenceExecutionClaim(session,new ObjectId(state.admittedActor()),lease.organizationId());
                require(db.getCollection(ROOTS).updateOne(session,active(lease,"CLAIMED",null,written),
                        combine(set("nativeAttemptState","EFFECT_PREPARED"),set("nativeInvocation",invocation),
                                set("nativePreparedAt",written),set("updatedAt",written))).getModifiedCount()==1L);
                terminalAudit(session,lease,"NATIVE_EFFECT_PREPARED","native-effect-prepared-event-v2",state.policyRevision(),
                        written,0,null);
                return Optional.of(state);
            });
            if(!(prepared instanceof AdmissionTransactionRunner.Committed<Optional<Prepared>> committed))
                return CompletionOutcome.RECONCILIATION_REQUIRED;
            if(committed.value().isEmpty())return CompletionOutcome.NOT_ELIGIBLE;
            var state=committed.value().orElseThrow();
            if(!lease.expiresAt().isAfter(clock.instant()))return CompletionOutcome.RECONCILIATION_REQUIRED;
            var results=new ArrayList<Document>();
            Instant sealedAt=clock.instant();
            Date expiry=Date.from(sealedAt.plus(resultRetention));
            for(int ordinal=0;ordinal<state.snapshot().getTasks().size();ordinal++) {
                if(!lease.expiresAt().isAfter(clock.instant()))return CompletionOutcome.RECONCILIATION_REQUIRED;
                var task=state.snapshot().getTasks().get(ordinal);
                var parameters=(DataTransformTaskParameters)task.getParameters();
                Object nativeResult=DataTransformUtils.calculateStringHash(parameters.getInputData(),"SHA-256");
                if(!(nativeResult instanceof String digest) || !digest.matches("[0-9a-f]{64}"))
                    return CompletionOutcome.RECONCILIATION_REQUIRED;
                byte[] bytes=digest.getBytes(StandardCharsets.US_ASCII);
                try {
                    String resultId=resultIdentity(lease,ordinal,task.getTaskId(),state.digest());
                    var envelope=protection.sealMountedNative(resultContext(lease,resultId),bytes,lease.payloadKeyVersion());
                    require(envelope.formatVersion()==1 && envelope.ciphertext().length==80
                            && lease.payloadKeyVersion().equals(envelope.keyVersion()) && envelope.wrappedDataKey().length==61);
                    results.add(new Document("_id",resultId).append("schemaVersion",1).append("organizationId",lease.organizationId())
                            .append("rootExecutionId",lease.executionId()).append("workflowDefinitionId",lease.pin().definitionId())
                            .append("workflowVersion",lease.pin().version()).append("snapshotId",state.snapshot().getId())
                            .append("wakeGeneration",0L).append("workerFence",lease.fence()).append("workerAttempt",lease.attempt())
                            .append("ordinal",(long)ordinal).append("taskRef",task.getTaskId())
                            .append("effectClassification","DETERMINISTIC_LOCAL_SHA256").append("classification","CLASSIFIED_WORKFLOW_DATA")
                            .append("purpose","WORKFLOW_RECOVERY").append("formatVersion",envelope.formatVersion())
                            .append("keyVersion",envelope.keyVersion()).append("wrappedDataKey",new Binary(envelope.wrappedDataKey()))
                            .append("nonce",new Binary(envelope.nonce())).append("ciphertext",new Binary(envelope.ciphertext()))
                            .append("expiresAt",expiry));
                } finally { Arrays.fill(bytes,(byte)0); }
            }
            var terminal=runner.run((session,now)->{
                var exact=readAttempt(session,lease,now,"EFFECT_PREPARED",invocation);
                if(exact.isEmpty())return false;
                var latest=exact.orElseThrow();
                if(!state.digest().equals(latest.digest()) || state.slotEpoch()!=latest.slotEpoch()
                        || !state.admittedActor().equals(latest.admittedActor()) || !state.admissionId().equals(latest.admissionId())
                        || results.size()!=lease.taskIds().size())return false;
                Date written=Date.from(clock.instant());
                if(!lease.expiresAt().isAfter(written.toInstant()) || !expiry.after(written))return false;
                var resultRows=db.getCollection(RESULTS);
                if(resultRows.find(session,eq("rootExecutionId",lease.executionId())).hintString(RESULT_INDEX).limit(1).first()!=null)return false;
                // Exact expected ordinal identities only, and no previous result for this attempt.
                for(var row:results) if(resultRows.find(session,eq("_id",row.get("_id"))).first()!=null)return false;
                sourceFence.fenceExecutionClaim(session,new ObjectId(latest.admittedActor()),lease.organizationId());
                var slots=db.getCollection(SLOTS);
                var slot=slots.find(session,eq("_id",lease.executionId())).first();
                var guards=db.getCollection(GUARDS);
                var guard=guards.find(session,eq("_id",lease.organizationId())).first();
                require(slot!=null && guard!=null);
                require(guards.updateOne(session,and(eq("_id",lease.organizationId()),eq("revision",latest.policyRevision()),
                        eq("concurrencyEpoch",latest.slotEpoch()),eq("concurrencyInUse",guard.getLong("concurrencyInUse"))),
                        inc("concurrencyInUse",-1L)).getModifiedCount()==1L);
                require(slots.updateOne(session,and(eq("_id",lease.executionId()),eq("status","HELD"),
                        eq("workerFence",lease.fence()),eq("workerAttempt",lease.attempt()),eq("inventoryEpoch",latest.slotEpoch()),
                        eq("nativePayloadKeyVersion",lease.payloadKeyVersion()),eq("nativePayloadKeyBinding",lease.payloadKeyBinding())),
                        combine(set("status","RELEASED"),set("releasedAt",written),
                                set("releasePolicyRevision",latest.policyRevision()),set("releaseEvidenceKind","NATIVE_CLASSIFIED_TERMINAL_V2")))
                        .getModifiedCount()==1L);
                // Authenticate exact encrypted evidence separately from encryption. This supports
                // read-only duplicate delivery verification without opening classified payloads.
                var completedRows=results.stream().map(row->new Document(row).append("completedAt",written)).toList();
                String terminalDigest=terminalDigest(lease,state.digest(),latest.admissionId(),latest.admittedActor(),invocation,latest.slotEpoch(),
                        latest.policyRevision(),written,completedRows,now);
                require(terminalDigest!=null);
                for(var row:completedRows)resultRows.insertOne(session,row);
                require(db.getCollection(ROOTS).updateOne(session,active(lease,"EFFECT_PREPARED",invocation,written),
                        combine(set("status","COMPLETED"),set("nativeAttemptState","COMPLETED"),set("nativeResultCount",results.size()),
                                set("concurrencySlotHeld",false),set("endTime",written),set("updatedAt",written),
                                set("nativeTerminalOwner",lease.owner()),set("nativeTerminalPolicyRevision",latest.policyRevision()),
                                set("nativeTerminalEvidenceDigest",terminalDigest),
                                unset("workerOwner"),unset("workerLeaseUntil"))).getModifiedCount()==1L);
                terminalAudit(session,lease,"NATIVE_EXECUTION_COMPLETED","native-execution-completed-event-v2",latest.policyRevision(),
                        written,results.size(),terminalDigest);
                return true;
            });
            return terminal instanceof AdmissionTransactionRunner.Committed<Boolean> finished && Boolean.TRUE.equals(finished.value())
                    ? CompletionOutcome.COMPLETED : CompletionOutcome.RECONCILIATION_REQUIRED;
        } catch(RuntimeException failure) {
            // No raw source, result, provider failure or transaction exception is emitted.
            return CompletionOutcome.RECONCILIATION_REQUIRED;
        }
    }

    private Optional<Prepared> readAttempt(ClientSession session,Lease lease,Instant now,String attemptState,String invocation) {
        if(lease.pin()==null || !lease.organizationId().equals(lease.pin().organizationId())
                || !uuid(lease.executionId()) || !opaque(lease.owner()) || lease.fence()!=1L || lease.attempt()!=1L
                || !opaque(lease.payloadKeyVersion()) || !hexDigest(lease.payloadKeyBinding())
                || lease.expiresAt()==null || !lease.expiresAt().isAfter(now))return Optional.empty();
        if(!nativeMarkersReady(session))throw new Unavailable();
        var root=db.getCollection(ROOTS).find(session,active(lease,attemptState,invocation,Date.from(now))).first();
        if(root==null || !ExecutionProtocol.NATIVE_DURABLE_V1.equals(root.get(ExecutionProtocol.FIELD))
                || !"RUNNING".equals(root.get("status")) || !lease.organizationId().equals(root.get("organizationId"))
                || !Long.valueOf(lease.fence()).equals(root.get("workerFence")) || !Long.valueOf(lease.attempt()).equals(root.get("workerAttempt"))
                || !lease.owner().equals(root.get("workerOwner")) || !Date.from(lease.expiresAt()).equals(root.get("workerLeaseUntil"))
                || !Long.valueOf(0).equals(root.get("wakeGeneration")) || !attemptState.equals(root.get("nativeAttemptState"))
                || !Objects.equals(invocation,root.get("nativeInvocation"))
                || !Boolean.TRUE.equals(root.get("concurrencySlotHeld"))
                || !(root.get("concurrencySlotEpoch") instanceof Long epoch) || epoch<1
                || !lease.pin().definitionId().equals(root.get("workflowDefinitionId"))
                || !lease.pin().definitionId().equals(root.get("workflowId"))
                || !Integer.valueOf(lease.pin().version()).equals(root.get("workflowVersion"))
                || !lease.taskIds().equals(root.get("nativeTaskIds")) || root.containsKey("nativeResultCount")
                || !lease.payloadKeyVersion().equals(root.get("nativePayloadKeyVersion"))
                || !lease.payloadKeyBinding().equals(root.get("nativePayloadKeyBinding"))
                || root.get("endTime")!=null || !(root.get("createdBy") instanceof String actor) || !actor.matches("[0-9a-f]{24}")
                || !(root.get("admissionId") instanceof String admission) || !admission.matches("[0-9a-f]{64}"))
            return Optional.empty();
        var ledger=db.getCollection(ADMISSIONS).find(session,eq("_id",admission)).first();
        if(ledger==null || !lease.organizationId().equals(ledger.get("organizationId"))
                || !lease.executionId().equals(ledger.get("rootExecutionId")) || !actor.equals(ledger.get("actorRef"))
                || !lease.pin().definitionId().equals(ledger.get("workflowDefinitionId"))
                || !Integer.valueOf(lease.pin().version()).equals(ledger.get("workflowVersion"))
                || !"MANUAL_V1".equals(ledger.get("originNamespace")) || !"PRODUCTION".equals(ledger.get("pool"))
                || !"CHARGED".equals(ledger.get("quotaState")) || !(ledger.get("policyRevision") instanceof Long admittedRevision)
                || admittedRevision<1 || !(ledger.get("entitlementRevision") instanceof Long admittedEntitlement)
                || admittedEntitlement<1) return Optional.empty();
        var admittedGraph=NativeGraphBinding.readPair(root,ledger).orElse(null);
        if(admittedGraph==null || !(ledger.get("eventId") instanceof String acceptedEvent) || !uuid(acceptedEvent))
            return Optional.empty();
        var admissionAudit=db.getCollection(JOURNAL).find(session,eq("_id",acceptedEvent)).hintString("_id_")
                .maxTime(5,TimeUnit.SECONDS).first();
        if(admissionAudit==null || !acceptedEvent.equals(admissionAudit.get("eventId"))
                || !hmac.digest("accepted-event-v1",admission).equals(admissionAudit.get("operationEventKey"))
                || !"VERIFIED_ORG".equals(admissionAudit.get("partitionType"))
                || !lease.organizationId().equals(admissionAudit.get("partitionScopeId"))
                || !lease.organizationId().equals(admissionAudit.get("organizationId"))
                || !lease.executionId().equals(admissionAudit.get("rootRunId"))
                || !lease.pin().definitionId().equals(admissionAudit.get("workflowId"))
                || !Integer.valueOf(lease.pin().version()).equals(admissionAudit.get("workflowVersion"))
                || !actor.equals(admissionAudit.get("actorRef"))
                || !"ROOT_ADMISSION".equals(admissionAudit.get("action"))
                || !"ACCEPTED".equals(admissionAudit.get("outcome"))
                || !admittedRevision.equals(admissionAudit.get("policyVersion"))
                || !admittedEntitlement.equals(admissionAudit.get("entitlementVersion"))
                || !admittedGraph.matches(admissionAudit)
                || !hasAcceptedDelivery(session,acceptedEvent,lease.organizationId()))return Optional.empty();
        if(!hasAuditEvidence(session,lease,"WORKER_CLAIM",nativeEventKey("native-worker-claim-event-v2",lease)))
            return Optional.empty();
        if("EFFECT_PREPARED".equals(attemptState) && !hasAuditEvidence(session,lease,"NATIVE_EFFECT_PREPARED",
                nativeEventKey("native-effect-prepared-event-v2",lease)))
            return Optional.empty();
        var slot=db.getCollection(SLOTS).find(session,eq("_id",lease.executionId())).first();
        if(slot==null || !lease.organizationId().equals(slot.get("organizationId"))
                || !lease.executionId().equals(slot.get("rootExecutionId")) || !Long.valueOf(0).equals(slot.get("wakeGeneration"))
                || !Long.valueOf(lease.fence()).equals(slot.get("workerFence")) || !Long.valueOf(lease.attempt()).equals(slot.get("workerAttempt"))
                || !"HELD".equals(slot.get("status")) || !Long.valueOf(epoch).equals(slot.get("inventoryEpoch"))
                || !lease.payloadKeyVersion().equals(slot.get("nativePayloadKeyVersion"))
                || !lease.payloadKeyBinding().equals(slot.get("nativePayloadKeyBinding"))
                || !(slot.get("policyRevision") instanceof Long slotRevision) || slotRevision<admittedRevision
                || slot.containsKey("releasedAt")) return Optional.empty();
        var guard=db.getCollection(GUARDS).find(session,eq("_id",lease.organizationId())).first();
        if(guard==null || !lease.organizationId().equals(guard.get("organizationId")) || !"ACTIVE".equals(guard.get("state"))
                || !"READY".equals(guard.get("concurrencyState")) || !Integer.valueOf(1).equals(guard.get("quotaAccountingProtocol"))
                || !Boolean.TRUE.equals(guard.get("continuityReady")) || guard.containsKey("stagedTransition") || guard.containsKey("pendingEntitlement")
                || !Long.valueOf(epoch).equals(guard.get("concurrencyEpoch"))
                || !(guard.get("revision") instanceof Long revision) || revision<slotRevision || revision==Long.MAX_VALUE
                || !(guard.get("entitlementRevision") instanceof Long currentEntitlement) || currentEntitlement<admittedEntitlement
                || !(guard.get("concurrencyInUse") instanceof Long inUse) || inUse<1
                || !(guard.get("concurrencyCap") instanceof Long cap) || cap<inUse) return Optional.empty();
        var snapshot=resolver.resolveSnapshot(session,lease.pin()).orElse(null);
        var plan=DurableLinearGraphValidator.validate(lease.pin(),snapshot);
        if(plan.isEmpty() || !lease.taskIds().equals(plan.orElseThrow().orderedTaskIds())
                || !snapshot.getId().equals(root.get("nativeSnapshotId")))return Optional.empty();
        String digest=sourceDigest(lease.pin(),snapshot);
        if(!digest.equals(root.get("nativeSourceDigest")) || !admittedGraph.digest().equals(digest)
                || !admittedGraph.snapshotId().equals(snapshot.getId()))return Optional.empty();
        return Optional.of(new Prepared(snapshot,digest,actor,admission,epoch,revision));
    }

    private boolean hasAcceptedDelivery(ClientSession session,String eventId,String org) {
        var delivery=db.getCollection(DELIVERY).find(session,eq("_id",eventId)).hintString("_id_")
                .maxTime(5,TimeUnit.SECONDS).first();
        return delivery!=null && Integer.valueOf(1).equals(delivery.get("schemaVersion"))
                && eventId.equals(delivery.get("_id")) && eventId.equals(delivery.get("eventId"))
                && "CANONICAL_PROJECTION".equals(delivery.get("sinkId"))
                && "VERIFIED_ORG".equals(delivery.get("partitionType")) && org.equals(delivery.get("partitionScopeId"));
    }

    private boolean hasAuditEvidence(ClientSession session,Lease lease,String action,String eventKey) {
        var rows=db.getCollection(JOURNAL).find(session,and(eq("partitionType","VERIFIED_ORG"),
                eq("partitionScopeId",lease.organizationId()),eq("operationEventKey",eventKey)))
                .hintString(EVENT_INDEX).limit(2).maxTime(5,TimeUnit.SECONDS).into(new ArrayList<>());
        if(rows.size()!=1)return false;
        var event=rows.getFirst();
        if(!eventKey.equals(event.get("operationEventKey")) || !"VERIFIED_ORG".equals(event.get("partitionType"))
                || !lease.organizationId().equals(event.get("organizationId")) || !lease.organizationId().equals(event.get("partitionScopeId"))
                || !lease.executionId().equals(event.get("rootRunId")) || !lease.pin().definitionId().equals(event.get("workflowId"))
                || !Integer.valueOf(lease.pin().version()).equals(event.get("workflowVersion")) || !action.equals(event.get("action"))
                || !"ACCEPTED".equals(event.get("outcome")) || !lease.owner().equals(event.get("actorRef"))
                || !Long.valueOf(0).equals(event.get("wakeGeneration")) || !Long.valueOf(1).equals(event.get("workerFence"))
                || !Long.valueOf(1).equals(event.get("workerAttempt")) || !(event.get("eventId") instanceof String eventId)
                || !uuid(eventId) || !eventId.equals(event.get("_id")))return false;
        var delivery=db.getCollection(DELIVERY).find(session,eq("_id",eventId)).first();
        return delivery!=null && eventId.equals(delivery.get("eventId")) && "CANONICAL_PROJECTION".equals(delivery.get("sinkId"))
                && "VERIFIED_ORG".equals(delivery.get("partitionType")) && lease.organizationId().equals(delivery.get("partitionScopeId"));
    }

    private static org.bson.conversions.Bson nativeRootProtocol() {
        return and(eq(ExecutionProtocol.FIELD,ExecutionProtocol.NATIVE_DURABLE_V1),
                type(ExecutionProtocol.FIELD,BsonType.STRING),not(type(ExecutionProtocol.FIELD,BsonType.ARRAY)));
    }

    private static org.bson.conversions.Bson active(Lease lease,String state,String invocation,Date now) {
        return and(eq("_id",lease.executionId()),nativeRootProtocol(),eq("organizationId",lease.organizationId()),eq("status","RUNNING"),
                eq("wakeGeneration",0L),eq("workerFence",lease.fence()),eq("workerAttempt",lease.attempt()),
                eq("workerOwner",lease.owner()),eq("workerLeaseUntil",Date.from(lease.expiresAt())),gt("workerLeaseUntil",now),
                eq("nativePayloadKeyVersion",lease.payloadKeyVersion()),eq("nativePayloadKeyBinding",lease.payloadKeyBinding()),
                eq("nativeAttemptState",state),invocation==null?exists("nativeInvocation",false):eq("nativeInvocation",invocation));
    }

    private String resultIdentity(Lease lease,int ordinal,String task,String source) {
        return resultIdentity(lease.organizationId(),lease.executionId(),lease.pin(),lease.fence(),lease.attempt(),ordinal,task,source);
    }

    private String resultIdentity(String org,String execution,Pin pin,long fence,long attempt,int ordinal,String task,String source) {
        return hmac.digest("native-result-ordinal-v1",org,execution,pin.definitionId(),
                Integer.toString(pin.version()),source,"0",Long.toString(fence),Long.toString(attempt),Integer.toString(ordinal),task);
    }

    static ClassifiedPayloadProtection.Context resultContext(Lease lease,String resultId) {
        return resultContext(lease.organizationId(),lease.pin(),resultId);
    }

    private static ClassifiedPayloadProtection.Context resultContext(String org,Pin pin,String resultId) {
        return new ClassifiedPayloadProtection.Context(org,ClassifiedPayloadProtection.ResourceKind.TASK_ATTEMPT,
                resultId,pin.version(),"native-sha256-result-v1",
                ClassifiedPayloadProtection.Classification.CLASSIFIED_WORKFLOW_DATA,ClassifiedPayloadProtection.Purpose.WORKFLOW_RECOVERY);
    }

    private record PayloadKeyPin(String version,String binding) {
        @Override public String toString(){return "PayloadKeyPin[redacted]";}
    }

    /**
     * Only fixed, local mounted provider identity checks occur inside Mongo callbacks.
     * No access policy, external KMS, content seal/open or arbitrary caller-supplied
     * authority is invoked. Persist only the separate admission-HMAC binding, never
     * the underlying provider proofs or raw materials.
     */
    private Optional<PayloadKeyPin> payloadKeyPin(ClassifiedPayloadProtection protection,String org,String execution,
                                                 Pin pin,List<String> tasks,long fence,long attempt,String source) {
        if(tasks.isEmpty() || tasks.size()>DurableLinearGraphValidator.MAX_STEPS || !org.equals(pin.organizationId()))
            return Optional.empty();
        try {
            var evidence=new ArrayList<String>();
            evidence.addAll(List.of("native-mounted-key-binding-v1",org,execution,pin.definitionId(),
                    Integer.toString(pin.version()),source,"0",Long.toString(fence),Long.toString(attempt)));
            String version=null;
            for(int ordinal=0;ordinal<tasks.size();ordinal++) {
                String resultId=resultIdentity(org,execution,pin,fence,attempt,ordinal,tasks.get(ordinal),source);
                var identity=protection.currentMountedNativeSealIdentity(resultContext(org,pin,resultId));
                if(!opaque(identity.version()) || !hexDigest(identity.contextProof())
                        || version!=null && !version.equals(identity.version()))return Optional.empty();
                version=identity.version();
                evidence.addAll(List.of(resultId,Integer.toString(ordinal),version,identity.contextProof()));
            }
            return Optional.of(new PayloadKeyPin(version,hmac.digest(evidence.toArray(String[]::new))));
        } catch(RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    private String nativeEventKey(String domain,Lease lease) {
        return hmac.digest(domain,lease.organizationId(),lease.executionId(),"0",Long.toString(lease.fence()),
                Long.toString(lease.attempt()),lease.payloadKeyVersion(),lease.payloadKeyBinding());
    }

    private static boolean constantDigestEquals(String expected,String actual) {
        return hexDigest(expected) && hexDigest(actual) && java.security.MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.US_ASCII),actual.getBytes(StandardCharsets.US_ASCII));
    }

    private void terminalAudit(ClientSession session,Lease lease,String action,String domain,long revision,Date written,int resultCount,String terminalDigest) {
        String eventId=UUID.randomUUID().toString();
        var auditEvent=new Document("_id",eventId).append("eventId",eventId)
                .append("schemaVersion",1).append("partitionType","VERIFIED_ORG").append("partitionScopeId",lease.organizationId())
                .append("organizationId",lease.organizationId()).append("operationEventKey",nativeEventKey(domain,lease))
                .append("operationId",lease.executionId()).append("correlationId",lease.executionId()).append("domain","EXECUTION")
                .append("action",action).append("source","ENGINE").append("producer","native-worker").append("actorKind","SERVICE")
                .append("actorRef",lease.owner()).append("resourceType","WORKFLOW_EXECUTION").append("resourceId",lease.executionId())
                .append("rootRunId",lease.executionId()).append("workflowId",lease.pin().definitionId()).append("workflowVersion",lease.pin().version())
                .append("wakeGeneration",0L).append("workerFence",lease.fence()).append("workerAttempt",lease.attempt())
                .append("outcome","ACCEPTED").append("effectClassification","DETERMINISTIC_LOCAL_SHA256").append("resultCount",resultCount)
                .append("policyVersion",revision).append("occurredAt",written).append("recordedAt",written);
        if(terminalDigest!=null)auditEvent.append("terminalEvidenceDigest",terminalDigest);
        db.getCollection(JOURNAL).insertOne(session,auditEvent);
        db.getCollection(DELIVERY).insertOne(session,new Document("_id",eventId).append("schemaVersion",1)
                .append("partitionType","VERIFIED_ORG").append("partitionScopeId",lease.organizationId()).append("eventId",eventId)
                .append("sinkId","CANONICAL_PROJECTION").append("status","PENDING").append("dueAt",written)
                .append("attempts",0L).append("publisherFence",0L));
    }

    /**
     * New key-pinned schema only. An old marker coexisting with the new ones
     * still denies; the operator must drain old binaries and reconcile legacy
     * rows before removing markers. This class never provisions/removes them.
     */
    private boolean nativeMarkersReady(ClientSession session) {
        var markers=db.getCollection(SCHEMA);
        return ManagedAdmissionHmacPreparation.matchesRequired(session,db,hmac)
                && preparationMarker().equals(markers.find(session,eq("_id",MARKER)).first())
                && terminalPreparationMarker().equals(markers.find(session,eq("_id",TERMINAL_MARKER)).first())
                && markers.find(session,eq("_id",LEGACY_CLAIM_MARKER)).first()==null
                && markers.find(session,eq("_id",LEGACY_TERMINAL_MARKER)).first()==null
                && AcceptedRootPublication.preparationMarker().equals(markers.find(session,eq("_id",AcceptedRootPublication.MARKER)).first())
                && DispatchOutboxStore.preparationMarker().equals(markers.find(session,eq("_id",DispatchOutboxStore.MARKER)).first());
    }

    /** Verify terminal prerequisites before any new claim. No automatic schema/key provisioning. */
    boolean deliveryPrepared(){
        try {
            requireIndexes(); requireResultCollection();
            var result=runner.run((session,now)->nativeMarkersReady(session));
            return result instanceof AdmissionTransactionRunner.Committed<Boolean> committed && Boolean.TRUE.equals(committed.value());
        } catch(RuntimeException unavailable){return false;}
    }

    /** A duplicate is acknowledged only with verified durable terminal evidence, never merely COMPLETED status. */
    boolean verifiesCompletedDuplicate(Envelope envelope) {
        if(envelope==null || envelope.wakeGeneration()!=0 || !uuid(envelope.executionId()))return false;
        try {
            requireIndexes(); requireResultCollection();
            var result=runner.run((session,now)->{
                if(!nativeMarkersReady(session))return false;
                String id=envelope.executionId();
                var root=db.getCollection(ROOTS).find(session,eq("_id",id)).first();
                if(root==null || !ExecutionProtocol.NATIVE_DURABLE_V1.equals(root.get(ExecutionProtocol.FIELD))
                        || !"COMPLETED".equals(root.get("status")) || !"COMPLETED".equals(root.get("nativeAttemptState"))
                        || !"ASYNC".equals(root.get("executionType")) || !"MANUAL".equals(root.get("triggeredBy"))
                        || !"PRODUCTION".equals(root.get("pool")) || !Boolean.FALSE.equals(root.get("concurrencySlotHeld"))
                        || root.containsKey("workerOwner") || root.containsKey("workerLeaseUntil")
                        || !Long.valueOf(0).equals(root.get("wakeGeneration")) || !Long.valueOf(1).equals(root.get("workerFence"))
                        || !Long.valueOf(1).equals(root.get("workerAttempt"))
                        || !(root.get("organizationId") instanceof String org) || !opaque(org)
                        || !(root.get("workflowDefinitionId") instanceof String definition) || !opaque(definition)
                        || !definition.equals(root.get("workflowId"))
                        || !(root.get("workflowVersion") instanceof Integer version) || version<1
                        || !(root.get("admissionId") instanceof String admission) || !hexDigest(admission)
                        || !(root.get("createdBy") instanceof String actor) || !actor.matches("[0-9a-f]{24}")
                        || !(root.get("nativeTerminalOwner") instanceof String owner) || !opaque(owner)
                        || !(root.get("nativeTerminalPolicyRevision") instanceof Long revision) || revision<1
                        || !(root.get("nativeInvocation") instanceof String invocation) || !uuid(invocation)
                        || !(root.get("nativeSourceDigest") instanceof String source) || !hexDigest(source)
                        || !(root.get("nativePayloadKeyVersion") instanceof String keyVersion) || !opaque(keyVersion)
                        || !(root.get("nativePayloadKeyBinding") instanceof String keyBinding) || !hexDigest(keyBinding)
                        || !(root.get("nativeTerminalEvidenceDigest") instanceof String storedDigest) || !hexDigest(storedDigest)
                        || !(root.get("concurrencySlotEpoch") instanceof Long epoch) || epoch<1
                        || !(root.get("endTime") instanceof Date end) || end.toInstant().isAfter(now)
                        || !(root.get("nativePreparedAt") instanceof Date prepared) || prepared.after(end)
                        || !(root.get("nativeResultCount") instanceof Integer count) || count<1
                        || count>DurableLinearGraphValidator.MAX_STEPS)return false;
                var ledger=db.getCollection(ADMISSIONS).find(session,eq("_id",admission)).first();
                if(ledger==null || !org.equals(ledger.get("organizationId")) || !id.equals(ledger.get("rootExecutionId"))
                        || !actor.equals(ledger.get("actorRef")) || !definition.equals(ledger.get("workflowDefinitionId"))
                        || !definition.equals(ledger.get("workflowId")) || !Integer.valueOf(version).equals(ledger.get("workflowVersion"))
                        || !"CHARGED".equals(ledger.get("quotaState")) || !"PRODUCTION".equals(ledger.get("pool"))
                        || !"MANUAL_V1".equals(ledger.get("originNamespace"))
                        || !(ledger.get("entitlementRevision") instanceof Long admittedEntitlement) || admittedEntitlement<1
                        || !(ledger.get("policyRevision") instanceof Long admittedRevision) || admittedRevision<1 || admittedRevision>revision
                        || !(ledger.get("eventId") instanceof String admissionEvent) || !uuid(admissionEvent))return false;
                var admittedGraph=NativeGraphBinding.readPair(root,ledger).orElse(null);
                if(admittedGraph==null)return false;
                var admissionAudit=db.getCollection(JOURNAL).find(session,eq("_id",admissionEvent)).hintString("_id_")
                        .maxTime(5,TimeUnit.SECONDS).first();
                if(admissionAudit==null || !admissionEvent.equals(admissionAudit.get("eventId"))
                        || !hmac.digest("accepted-event-v1",admission).equals(admissionAudit.get("operationEventKey"))
                        || !"VERIFIED_ORG".equals(admissionAudit.get("partitionType")) || !org.equals(admissionAudit.get("partitionScopeId"))
                        || !org.equals(admissionAudit.get("organizationId")) || !id.equals(admissionAudit.get("rootRunId"))
                        || !actor.equals(admissionAudit.get("actorRef")) || !definition.equals(admissionAudit.get("workflowId"))
                        || !Integer.valueOf(version).equals(admissionAudit.get("workflowVersion"))
                        || !admittedEntitlement.equals(admissionAudit.get("entitlementVersion"))
                        || !admittedRevision.equals(admissionAudit.get("policyVersion"))
                        || !admittedGraph.matches(admissionAudit)
                        || !"ROOT_ADMISSION".equals(admissionAudit.get("action")) || !"ACCEPTED".equals(admissionAudit.get("outcome"))
                        || !hasAcceptedDelivery(session,admissionEvent,org))return false;
                var dispatch=db.getCollection(DISPATCH).find(session,eq("_id",envelope.intentId())).first();
                if(dispatch==null || !org.equals(dispatch.get("organizationId")) || !id.equals(dispatch.get("executionId"))
                        || !Integer.valueOf(1).equals(dispatch.get("schemaVersion")) || !Long.valueOf(0).equals(dispatch.get("wakeGeneration"))
                        || !"SENT".equals(dispatch.get("status")) || !(dispatch.get("sentAt") instanceof Date sent) || sent.after(prepared)
                        || !(dispatch.get("publisherFence") instanceof Long publisherFence) || publisherFence<1
                        || !(dispatch.get("attempts") instanceof Long dispatchAttempts) || dispatchAttempts<1
                        || dispatch.containsKey("publisherOwner") || dispatch.containsKey("leaseUntil"))return false;
                var slot=db.getCollection(SLOTS).find(session,eq("_id",id)).first();
                if(slot==null || !"RELEASED".equals(slot.get("status")) || !org.equals(slot.get("organizationId"))
                        || !id.equals(slot.get("rootExecutionId")) || !Long.valueOf(0).equals(slot.get("wakeGeneration"))
                        || !Long.valueOf(1).equals(slot.get("workerFence")) || !Long.valueOf(1).equals(slot.get("workerAttempt"))
                        || !Long.valueOf(epoch).equals(slot.get("inventoryEpoch")) || !Long.valueOf(revision).equals(slot.get("releasePolicyRevision"))
                        || !keyVersion.equals(slot.get("nativePayloadKeyVersion")) || !keyBinding.equals(slot.get("nativePayloadKeyBinding"))
                        || !end.equals(slot.get("releasedAt")) || !"NATIVE_CLASSIFIED_TERMINAL_V2".equals(slot.get("releaseEvidenceKind")))return false;
                var pin=new Pin(org,definition,version);
                var snapshot=resolver.resolveSnapshot(session,pin).orElse(null);
                var plan=DurableLinearGraphValidator.validate(pin,snapshot);
                if(plan.isEmpty() || !snapshot.getId().equals(root.get("nativeSnapshotId"))
                        || !admittedGraph.snapshotId().equals(snapshot.getId()) || !admittedGraph.digest().equals(source)
                        || !sourceDigest(pin,snapshot).equals(source) || !plan.orElseThrow().orderedTaskIds().equals(root.get("nativeTaskIds"))
                        || plan.orElseThrow().orderedTaskIds().size()!=count)return false;
                // Lease is reconstructed only as immutable identity for audit/result verification;
                // it cannot be passed to a claim/effect function and grants no worker authority.
                var terminalIdentity=new Lease(org,id,pin,plan.orElseThrow().orderedTaskIds(),owner,1L,1L,end.toInstant(),keyVersion,keyBinding);
                if(!hasAuditEvidence(session,terminalIdentity,"WORKER_CLAIM",nativeEventKey("native-worker-claim-event-v2",terminalIdentity))
                        || !hasAuditEvidence(session,terminalIdentity,"NATIVE_EFFECT_PREPARED",
                            nativeEventKey("native-effect-prepared-event-v2",terminalIdentity))
                        || !hasAuditEvidence(session,terminalIdentity,"NATIVE_EXECUTION_COMPLETED",
                            nativeEventKey("native-execution-completed-event-v2",terminalIdentity)))return false;
                var terminalAudit=db.getCollection(JOURNAL).find(session,and(eq("partitionType","VERIFIED_ORG"),
                        eq("partitionScopeId",org),eq("operationEventKey",nativeEventKey("native-execution-completed-event-v2",terminalIdentity))))
                        .hintString(EVENT_INDEX).first();
                if(terminalAudit==null || !storedDigest.equals(terminalAudit.get("terminalEvidenceDigest"))
                        || !Integer.valueOf(count).equals(terminalAudit.get("resultCount")) || !Long.valueOf(revision).equals(terminalAudit.get("policyVersion"))
                        || !end.equals(terminalAudit.get("occurredAt")))return false;
                var rows=db.getCollection(RESULTS).find(session,eq("rootExecutionId",id)).hintString(RESULT_INDEX)
                        .sort(new Document("wakeGeneration",1).append("workerFence",1).append("workerAttempt",1).append("ordinal",1))
                        .limit(DurableLinearGraphValidator.MAX_STEPS+1).maxTime(5,TimeUnit.SECONDS).into(new ArrayList<>());
                if(rows.size()!=count)return false;
                String expected=terminalDigest(terminalIdentity,source,admission,actor,invocation,epoch,revision,end,rows,now);
                return constantDigestEquals(storedDigest,expected);
            });
            return result instanceof AdmissionTransactionRunner.Committed<Boolean> committed && Boolean.TRUE.equals(committed.value());
        } catch(RuntimeException unavailable) {
            return false;
        }
    }

    private static final Set<String> RESULT_KEYS=Set.of("_id","schemaVersion","organizationId","rootExecutionId",
            "workflowDefinitionId","workflowVersion","snapshotId","wakeGeneration","workerFence","workerAttempt","ordinal","taskRef",
            "effectClassification","classification","purpose","formatVersion","keyVersion","wrappedDataKey","nonce","ciphertext","expiresAt","completedAt");

    /** Authenticate exact ordinal ciphertext and terminal identity with the existing managed admission HMAC key. */
    private String terminalDigest(Lease identity,String source,String admissionId,String admittedActor,String invocation,long epoch,long revision,
                                  Date end,List<Document> rows,Instant now) {
        var parts=new ArrayList<String>();
        if(!opaque(identity.payloadKeyVersion()) || !hexDigest(identity.payloadKeyBinding()))return null;
        parts.addAll(List.of("native-terminal-evidence-v2",identity.organizationId(),identity.executionId(),
                identity.pin().definitionId(),Integer.toString(identity.pin().version()),identity.owner(),source,admissionId,admittedActor,invocation,
                identity.payloadKeyVersion(),identity.payloadKeyBinding(),
                "0",Long.toString(identity.fence()),Long.toString(identity.attempt()),Long.toString(epoch),Long.toString(revision),
                Long.toString(end.getTime()),Integer.toString(rows.size())));
        if(rows.size()!=identity.taskIds().size() || rows.isEmpty() || rows.size()>DurableLinearGraphValidator.MAX_STEPS)return null;
        for(int ordinal=0;ordinal<rows.size();ordinal++){
            var row=rows.get(ordinal); String task=identity.taskIds().get(ordinal);
            String resultId=resultIdentity(identity,ordinal,task,source);
            if(!RESULT_KEYS.equals(row.keySet()) || !resultId.equals(row.get("_id")) || !Integer.valueOf(1).equals(row.get("schemaVersion"))
                    || !identity.organizationId().equals(row.get("organizationId")) || !identity.executionId().equals(row.get("rootExecutionId"))
                    || !identity.pin().definitionId().equals(row.get("workflowDefinitionId")) || !Integer.valueOf(identity.pin().version()).equals(row.get("workflowVersion"))
                    || !(row.get("snapshotId") instanceof String snapshotId) || !opaque(snapshotId)
                    || !Long.valueOf(0).equals(row.get("wakeGeneration")) || !Long.valueOf(identity.fence()).equals(row.get("workerFence"))
                    || !Long.valueOf(identity.attempt()).equals(row.get("workerAttempt")) || !Long.valueOf(ordinal).equals(row.get("ordinal"))
                    || !task.equals(row.get("taskRef")) || !"DETERMINISTIC_LOCAL_SHA256".equals(row.get("effectClassification"))
                    || !"CLASSIFIED_WORKFLOW_DATA".equals(row.get("classification")) || !"WORKFLOW_RECOVERY".equals(row.get("purpose"))
                    || !Integer.valueOf(1).equals(row.get("formatVersion")) || !(row.get("keyVersion") instanceof String key)
                    || !identity.payloadKeyVersion().equals(key)
                    || !(row.get("expiresAt") instanceof Date expiry) || !expiry.toInstant().isAfter(now) || !expiry.after(end)
                    || Duration.between(end.toInstant(),expiry.toInstant()).compareTo(Duration.ofHours(24))>0 || !end.equals(row.get("completedAt")))
                return null;
            String wrapped=binaryEvidence(row.get("wrappedDataKey"),61,61),nonce=binaryEvidence(row.get("nonce"),12,12),
                    ciphertext=binaryEvidence(row.get("ciphertext"),80,80);
            if(wrapped==null || nonce==null || ciphertext==null)return null;
            parts.addAll(List.of(resultId,task,snapshotId,Integer.toString(ordinal),key,wrapped,nonce,ciphertext,Long.toString(expiry.getTime())));
        }
        return hmac.digest(parts.toArray(String[]::new));
    }

    private static String binaryEvidence(Object value,int minimum,int maximum){
        if(!(value instanceof Binary bytes) || bytes.getType()!=0)return null;
        byte[] data=bytes.getData();
        return data.length>=minimum && data.length<=maximum?Base64.getEncoder().encodeToString(data):null;
    }
    private static boolean hexDigest(String value){return value!=null && value.matches("[0-9a-f]{64}");}

    private void requireResultCollection() {
        // No implicit collection/index provisioning on execution.
        int count=0,seen=0;
        requireUniqueIndex(RESULTS,RESULT_INDEX,new Document("rootExecutionId",1).append("wakeGeneration",1)
                .append("workerFence",1).append("workerAttempt",1).append("ordinal",1));
        try(var cursor=db.getCollection(RESULTS).listIndexes().maxTime(5,TimeUnit.SECONDS).iterator()) {
            while(cursor.hasNext()) {
                var row=cursor.next();
                require(++seen<=64);
                if("_id_".equals(row.get("name")) && new Document("_id",1).equals(row.get("key"))
                        && !row.containsKey("partialFilterExpression") && !row.containsKey("expireAfterSeconds")
                        && (!row.containsKey("collation") || (row.get("collation") instanceof Document collation
                        && "simple".equals(collation.get("locale")))))count++;
            }
        }
        require(count==1);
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
