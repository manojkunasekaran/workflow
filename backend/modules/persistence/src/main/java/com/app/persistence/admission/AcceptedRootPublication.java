package com.app.persistence.admission;

import com.app.common.model.quota.ExecutionQuotaPolicy.Pool;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.bson.types.ObjectId;

import java.time.Instant;
import java.util.Date;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.set;

/**
 * Dormant charge + metadata journal + audit delivery + initial dispatch boundary.
 * Only the caller-owned transaction can commit. No route, broker send, schema DDL,
 * authority grant, generic metadata map, request data or secrets.
 */
final class AcceptedRootPublication {
    static final String JOURNAL = "canonical_audit_events";
    static final String DELIVERY = "audit_delivery_outbox";
    static final String DISPATCH = "execution_dispatch_outbox";
    static final String SCHEMA = "admission_schema_preparation";
    static final String MARKER = "accepted-root-publication-schema-v1";
    static final String EVENT_INDEX = "partitionType_1_partitionScopeId_1_operationEventKey_1";
    static final String DELIVERY_INDEX = "partitionType_1_partitionScopeId_1_eventId_1_sinkId_1";
    static final String DISPATCH_INDEX = "executionId_1_wakeGeneration_1";

    private final MongoDatabase db;
    private final AcceptedRootQuotaAccounting accounting;
    private final AdmissionHmac hmac;

    AcceptedRootPublication(MongoClient client, String database, byte[] stableKey) {
        this(new AdmissionHmac(stableKey),client,database);
    }

    AcceptedRootPublication(AdmissionHmac sharedHmac, MongoClient client, String database) {
        db = Objects.requireNonNull(client).getDatabase(database)
                .withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY)
                .withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        accounting = new AcceptedRootQuotaAccounting(sharedHmac,client,database);
        hmac=Objects.requireNonNull(sharedHmac);
    }

    record Receipt(AcceptedRootQuotaAccounting.Decision decision, String eventId) {}
    static final class Unavailable extends RuntimeException {
        Unavailable() { super("Accepted root publication unavailable"); }
    }

    /**
     * Server-only typed call. Caller must authorize exact source/actor/tenant/pin,
     * prepare real root + ledger or reauthorize a replay in the same session.
     * Initial PRODUCTION/MANUAL/ASYNC only, no provider side effects. The only supported replay
     * is an exact still-pending initial publication; a later lifecycle is not yet
     * supported and must be reconciled by a future scoped reader. Never synthesize
     * missing historical audit or dispatch records.
     */
    Receipt chargeAndRecord(ClientSession session,ObjectId verifiedActor,String org,String admissionId,
                            String rootId,Pool pool,Instant evaluatedAt) {
        try {
            require(session!=null && session.hasActiveTransaction());
            var tx=session.getTransactionOptions();
            require(ReadPreference.primary().equals(tx.getReadPreference())
                    && ReadConcern.SNAPSHOT.equals(tx.getReadConcern())
                    && WriteConcern.MAJORITY.withJournal(true).equals(tx.getWriteConcern()));
            require(verifiedActor!=null && opaque(org) && admissionId!=null && admissionId.matches("[0-9a-f]{64}")
                    && uuid(rootId) && pool==Pool.PRODUCTION && evaluatedAt!=null);
            requireMarker(session);
            require(ManagedAdmissionHmacPreparation.matchesRequired(session,db,hmac));
            // Read-only DDL inspection cannot be part of a Mongo transaction.
            // Deployment must freeze DDL and bound runtime principals; this verifies
            // current definitions, not a concurrent administrative drop/rebuild.
            requireUniqueIndex(JOURNAL,EVENT_INDEX,new Document("partitionType",1)
                    .append("partitionScopeId",1).append("operationEventKey",1));
            requireUniqueIndex(JOURNAL,"eventId_1",new Document("eventId",1));
            requireUniqueIndex(DELIVERY,DELIVERY_INDEX,new Document("partitionType",1)
                    .append("partitionScopeId",1).append("eventId",1).append("sinkId",1));
            requireUniqueIndex(DISPATCH,DISPATCH_INDEX,new Document("executionId",1).append("wakeGeneration",1));
            // The trusted source adapter must stamp the same exact admitted graph on
            // both provisional rows; reject an absent/mismatched identity before charging.
            var graph=NativeGraphBinding.readPair(
                    db.getCollection(AcceptedRootQuotaAccounting.ROOTS).find(session,eq("_id",rootId)).first(),
                    db.getCollection(AcceptedRootQuotaAccounting.ADMISSIONS).find(session,eq("_id",admissionId)).first())
                    .orElseThrow(Unavailable::new);
            var decision=accounting.charge(session,verifiedActor,org,admissionId,rootId,pool,evaluatedAt);
            Document ledger=db.getCollection(AcceptedRootQuotaAccounting.ADMISSIONS)
                    .find(session,eq("_id",admissionId)).first();
            Document root=db.getCollection(AcceptedRootQuotaAccounting.ROOTS)
                    .find(session,eq("_id",rootId)).first();
            require(graph.matches(ledger) && graph.matches(root) && "MANUAL_V1".equals(ledger.get("originNamespace"))
                    && "CHARGED".equals(ledger.get("quotaState")) && "QUEUED".equals(root.get("status"))
                    && "ASYNC".equals(root.get("executionType")) && "MANUAL".equals(root.get("triggeredBy"))
                    && Long.valueOf(0).equals(root.get("wakeGeneration")) && Long.valueOf(0).equals(root.get("workerFence"))
                    && root.get("targetTaskId")==null && ledger.get("quotaChargedAt") instanceof Date
                    && ledger.get("policyRevision") instanceof Long && ledger.get("entitlementRevision") instanceof Long
                    && ledger.get("workflowVersion") instanceof Integer
                    && ledger.get("workflowId") instanceof String && opaque(ledger.getString("workflowId")));
            Date time=ledger.getDate("quotaChargedAt");
            if (decision==AcceptedRootQuotaAccounting.Decision.CHARGED)
                require(Date.from(evaluatedAt).equals(time) && !ledger.containsKey("eventId"));
            String event;
            if(decision==AcceptedRootQuotaAccounting.Decision.CHARGED) {
                event=UUID.randomUUID().toString();
            } else {
                event=ledger.get("eventId") instanceof String value ? value : null;
                require(uuid(event));
            }
            String eventKey=hmac.digest("accepted-event-v1",admissionId);
            Document journal=new Document("_id",event).append("eventId",event)
                    .append("schemaVersion",1).append("partitionType","VERIFIED_ORG").append("partitionScopeId",org)
                    .append("organizationId",org).append("operationEventKey",eventKey)
                    .append("operationId",rootId).append("correlationId",rootId).append("domain","EXECUTION")
                    .append("action","ROOT_ADMISSION").append("source","MANUAL").append("producer","admission")
                    .append("actorKind","USER").append("actorRef",verifiedActor.toHexString())
                    .append("resourceType","WORKFLOW_EXECUTION").append("resourceId",rootId)
                    .append("workflowId",ledger.getString("workflowId")).append("workflowVersion",ledger.getInteger("workflowVersion"))
                    .append("rootRunId",rootId).append("wakeGeneration",0L).append("outcome","ACCEPTED")
                    .append("policyVersion",ledger.getLong("policyRevision")).append("entitlementVersion",ledger.getLong("entitlementRevision"))
                    .append("occurredAt",time).append("recordedAt",time);
            graph.stamp(journal);
            Document delivery=new Document("_id",event).append("schemaVersion",1)
                    .append("partitionType","VERIFIED_ORG").append("partitionScopeId",org)
                    .append("eventId",event).append("sinkId","CANONICAL_PROJECTION")
                    .append("status","PENDING").append("dueAt",time).append("attempts",0L).append("publisherFence",0L);
            Document dispatch=new Document("_id",rootId+":0").append("schemaVersion",1)
                    .append("executionId",rootId).append("organizationId",org).append("wakeGeneration",0L)
                    .append("status","PENDING").append("dueAt",time).append("attempts",0L).append("publisherFence",0L);

            // Read intended unique identities using the pre-provisioned indexes.
            // Bounded duplicate detection; missing index or schema marker fails closed.
            var journalRows=db.getCollection(JOURNAL).find(session,and(eq("partitionType","VERIFIED_ORG"),
                            eq("partitionScopeId",org),eq("operationEventKey",eventKey)))
                    .hintString(EVENT_INDEX).limit(2).maxTime(5,TimeUnit.SECONDS).into(new java.util.ArrayList<>());
            var deliveryRows=db.getCollection(DELIVERY).find(session,and(eq("partitionType","VERIFIED_ORG"),
                            eq("partitionScopeId",org),eq("eventId",event),eq("sinkId","CANONICAL_PROJECTION")))
                    .hintString(DELIVERY_INDEX).limit(2).maxTime(5,TimeUnit.SECONDS).into(new java.util.ArrayList<>());
            var dispatchRows=db.getCollection(DISPATCH).find(session,and(eq("executionId",rootId),eq("wakeGeneration",0L)))
                    .hintString(DISPATCH_INDEX).limit(2).maxTime(5,TimeUnit.SECONDS).into(new java.util.ArrayList<>());
            if(decision==AcceptedRootQuotaAccounting.Decision.CHARGED) {
                require(journalRows.isEmpty() && deliveryRows.isEmpty() && dispatchRows.isEmpty());
                db.getCollection(JOURNAL).insertOne(session,journal);
                db.getCollection(DELIVERY).insertOne(session,delivery);
                db.getCollection(DISPATCH).insertOne(session,dispatch);
                require(db.getCollection(AcceptedRootQuotaAccounting.ADMISSIONS).updateOne(session,
                        and(eq("_id",admissionId),eq("organizationId",org),eq("rootExecutionId",rootId),
                                eq("quotaState","CHARGED"),exists("eventId",false)),set("eventId",event))
                        .getModifiedCount()==1);
            } else {
                require(journalRows.size()==1 && journal.equals(journalRows.getFirst())
                        && deliveryRows.size()==1 && delivery.equals(deliveryRows.getFirst())
                        && dispatchRows.size()==1 && dispatch.equals(dispatchRows.getFirst()));
            }
            return new Receipt(decision,event);
        } catch(RuntimeException failure) {
            try { if(session!=null && session.hasActiveTransaction()) session.abortTransaction(); }
            catch(RuntimeException ignored) { /* caller discards session */ }
            throw failure;
        }
    }

    static Document preparationMarker() {
        return new Document("_id",MARKER).append("state","PREPARATION_SCHEMA").append("schemaVersion",1)
                .append("journal",JOURNAL).append("delivery",DELIVERY).append("dispatch",DISPATCH)
                .append("admittedGraphProtocol",NativeGraphBinding.SCHEMA)
                .append("journalIdentityIndex",EVENT_INDEX).append("journalEventIndex","eventId_1")
                .append("deliveryIdentityIndex",DELIVERY_INDEX).append("dispatchIdentityIndex",DISPATCH_INDEX);
    }

    private void requireMarker(ClientSession session) {
        require(preparationMarker().equals(db.getCollection(SCHEMA).find(session,eq("_id",MARKER)).first()));
    }

    private void requireUniqueIndex(String collection,String name,Document keys) {
        int seen=0,matching=0;
        try(var cursor=db.getCollection(collection).listIndexes().maxTime(5,TimeUnit.SECONDS).iterator()) {
            while(cursor.hasNext()) {
                var index=cursor.next();
                require(++seen<=64);
                if(!name.equals(index.get("name"))) continue;
                require(index.get("key") instanceof Document existing
                        && new java.util.ArrayList<>(keys.entrySet()).equals(new java.util.ArrayList<>(existing.entrySet()))
                        && Boolean.TRUE.equals(index.get("unique")) && !Boolean.TRUE.equals(index.get("sparse"))
                        && !Boolean.TRUE.equals(index.get("hidden")) && !index.containsKey("partialFilterExpression")
                        && !index.containsKey("expireAfterSeconds")
                        && (!index.containsKey("collation") || (index.get("collation") instanceof Document collation
                            && "simple".equals(collation.get("locale")))));
                matching++;
            }
        }
        require(matching==1);
    }
    private static boolean uuid(String value) {
        return value!=null && value.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }
    private static boolean opaque(String value) { return value!=null && value.matches("[A-Za-z0-9_-]{1,128}"); }
    private static void require(boolean flag) { if(!flag) throw new Unavailable(); }
}
