package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.app.common.model.quota.CalendarQuotaWindows;
import com.app.common.model.quota.ExecutionQuotaPolicy;
import com.app.common.model.quota.ExecutionQuotaPolicy.Pool;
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
import java.util.ArrayList;
import java.util.Date;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.inc;

/**
 * Dormant audited usage read. BoundContext must come from the verified server
 * session, not from a request body or caller-provided tenant/actor. No API/bean,
 * provisioning, live authority grant or independent DDL. Returns data only after
 * a confirmed transaction containing the authorized-access audit and delivery.
 */
final class OrganizationQuotaUsageStore {
    static final String MARKER = "organization-quota-usage-schema-v1";
    static final String BUCKET_INDEX = "scopeType_1_scopeId_1_pool_1_metric_1_zone_1_windowStartUtc_1_windowEndUtc_1";
    private static final String JOURNAL = AcceptedRootPublication.JOURNAL;
    private static final String DELIVERY = AcceptedRootPublication.DELIVERY;
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final SourceAuthorityPreparation source;
    private final ScopedSourceWriteFence fence;
    private final AdmissionHmac hmac;

    OrganizationQuotaUsageStore(MongoClient client, String database, Clock trustedClock,
                                AdmissionTransactionRunner.Limits limits, byte[] stableKey) {
        db=Objects.requireNonNull(client).getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        runner=new AdmissionTransactionRunner(client,trustedClock,limits);
        source=new SourceAuthorityPreparation(client,database);
        fence=new ScopedSourceWriteFence(client,database);
        hmac=new AdmissionHmac(stableKey);
    }

    sealed interface Dashboard permits Available, Denied, Unavailable {}
    record Available(String status, UsageProjection snapshot) implements Dashboard {
        Available(UsageProjection snapshot) { this("available",snapshot); }
        Available { if(!"available".equals(status)) throw new IllegalArgumentException(); Objects.requireNonNull(snapshot); }
    }
    record Denied(String status) implements Dashboard {
        Denied() { this("denied"); }
        Denied { if(!"denied".equals(status)) throw new IllegalArgumentException(); }
    }
    record Unavailable(String status) implements Dashboard {
        Unavailable() { this("unavailable"); }
        Unavailable { if(!"unavailable".equals(status)) throw new IllegalArgumentException(); }
    }
    // Exact named fields consumed by the dormant frontend decoder, no identifiers,
    // raw documents, generic metadata or binary floating-point counters.
    record UsageProjection(String revision,String zone,String evaluatedAtUtc,PoolUsage production,PoolUsage test) {}
    record PoolUsage(WindowUsage daily,WindowUsage monthly) {}
    record WindowUsage(String cap,String accepted,String remaining,String windowStartUtc,String nextResetUtc) {}

    /** operationId is a server-controlled unique access attempt identity, not raw request metadata. */
    Dashboard read(SourceAuthorityPreparation.BoundContext context, UUID operationId) {
        if(context==null || operationId==null) return new Unavailable();
        var result=runner.run((session,now)->execute(session,context,operationId,now));
        if(result instanceof AdmissionTransactionRunner.Committed<Dashboard> committed) return committed.value();
        // Never disclose projection from an uncertain/aborted audit or blindly replay it.
        return new Unavailable();
    }

    private Dashboard execute(ClientSession session,SourceAuthorityPreparation.BoundContext context,
                              UUID operationId,Instant now) {
        if(!source.hasCurrentOrganizationAdmin(session,context,now)) return new Denied();
        require(preparationMarker().equals(db.getCollection(AcceptedRootPublication.SCHEMA)
                .find(session,eq("_id",MARKER)).first()));
        // DDL inspection cannot join the Mongo transaction; coordinated deployment
        // must freeze DDL/privileges. Verify exact current index definitions, no auto repair.
        requireUniqueIndex(CollectionNames.ORGANIZATION_MEMBERSHIPS,SourceAuthorityPreparation.MEMBER_INDEX,
                new Document("userId",1).append("organizationId",1));
        requireUniqueIndex(AcceptedRootQuotaAccounting.USAGE,BUCKET_INDEX,UsageBucketIdentity.indexKeys());
        requireUniqueIndex(JOURNAL,AcceptedRootPublication.EVENT_INDEX,new Document("partitionType",1)
                .append("partitionScopeId",1).append("operationEventKey",1));
        requireUniqueIndex(JOURNAL,"eventId_1",new Document("eventId",1));
        requireUniqueIndex(DELIVERY,AcceptedRootPublication.DELIVERY_INDEX,new Document("partitionType",1)
                .append("partitionScopeId",1).append("eventId",1).append("sinkId",1));
        String org=context.organization();
        Document guard=db.getCollection(AcceptedRootQuotaAccounting.GUARDS).find(session,eq("_id",org)).first();
        require(guard!=null && org.equals(guard.get("_id")) && org.equals(guard.get("organizationId"))
                && "ACTIVE".equals(guard.get("state")) && Integer.valueOf(1).equals(guard.get("quotaAccountingProtocol"))
                && Boolean.TRUE.equals(guard.get("continuityReady")) && !guard.containsKey("stagedTransition")
                && !guard.containsKey("pendingEntitlement"));
        long revision=positive(guard,"revision"), sequence=nonnegative(guard,"admissionSequence");
        long readSequence=nonnegative(guard,"quotaReadSequence");
        require(revision<Long.MAX_VALUE && sequence<Long.MAX_VALUE && readSequence<Long.MAX_VALUE);
        var policy=new ExecutionQuotaPolicy(revision,ZoneId.of(guard.getString("zone")),
                new ExecutionQuotaPolicy.Limits(nonnegative(guard,"daily"),nonnegative(guard,"monthly")),
                new ExecutionQuotaPolicy.Limits(nonnegative(guard,"testDaily"),nonnegative(guard,"testMonthly")));
        var windows=CalendarQuotaWindows.at(policy,now);
        var production=pool(session,org,policy,Pool.PRODUCTION,windows);
        var test=pool(session,org,policy,Pool.TEST,windows);
        var snapshot=new UsageProjection(Long.toString(revision),policy.zone().getId(),now.toString(),production,test);

        String eventKey=hmac.digest("quota-read-v1",org,context.actor().toHexString(),operationId.toString());
        var existing=db.getCollection(JOURNAL).find(session,and(eq("partitionType","VERIFIED_ORG"),
                        eq("partitionScopeId",org),eq("operationEventKey",eventKey)))
                .hintString(AcceptedRootPublication.EVENT_INDEX).limit(2).maxTime(5,TimeUnit.SECONDS)
                .into(new ArrayList<>());
        require(existing.isEmpty()); // single-use audited operation; no replay of values
        fence.fenceAdmission(session,context.actor(),org);
        require(db.getCollection(AcceptedRootQuotaAccounting.GUARDS).updateOne(session,
                and(eq("_id",org),eq("state","ACTIVE"),eq("quotaAccountingProtocol",1),
                        eq("continuityReady",true),eq("revision",revision),eq("admissionSequence",sequence),
                        eq("quotaReadSequence",readSequence),exists("stagedTransition",false),
                        exists("pendingEntitlement",false)),inc("quotaReadSequence",1L)).getModifiedCount()==1);
        String event=UUID.randomUUID().toString();
        Date time=Date.from(now);
        // Authorization evidence, not a claim that bytes were viewed/delivered.
        db.getCollection(JOURNAL).insertOne(session,new Document("_id",event).append("eventId",event)
                .append("schemaVersion",1).append("partitionType","VERIFIED_ORG").append("partitionScopeId",org)
                .append("organizationId",org).append("operationEventKey",eventKey)
                .append("operationId",event).append("correlationId",event).append("domain","POLICY")
                .append("action","QUOTA_USAGE_ACCESS_AUTHORIZED").append("source","ADMIN").append("producer","quota-usage")
                .append("actorKind","USER").append("actorRef",context.actor().toHexString())
                .append("resourceType","ORGANIZATION_QUOTA_USAGE").append("resourceId",org)
                .append("outcome","ACCEPTED").append("policyVersion",revision)
                .append("occurredAt",time).append("recordedAt",time));
        db.getCollection(DELIVERY).insertOne(session,new Document("_id",event).append("schemaVersion",1)
                .append("partitionType","VERIFIED_ORG").append("partitionScopeId",org)
                .append("eventId",event).append("sinkId","CANONICAL_PROJECTION")
                .append("status","PENDING").append("dueAt",time).append("attempts",0L).append("publisherFence",0L));
        return new Available(snapshot);
    }

    private PoolUsage pool(ClientSession session,String org,ExecutionQuotaPolicy policy,Pool pool,
                           CalendarQuotaWindows windows) {
        long daily=count(session,org,policy,pool,UsageBucketIdentity.Metric.DAILY,windows.daily());
        long monthly=count(session,org,policy,pool,UsageBucketIdentity.Metric.MONTHLY,windows.monthly());
        require(daily<=monthly);
        return new PoolUsage(window(policy.limitsFor(pool).daily(),daily,windows.daily()),
                window(policy.limitsFor(pool).monthly(),monthly,windows.monthly()));
    }

    private long count(ClientSession session,String org,ExecutionQuotaPolicy policy,Pool pool,
                       UsageBucketIdentity.Metric metric,CalendarQuotaWindows.Window window) {
        Document identity=UsageBucketIdentity.document(hmac,org,pool,policy.zone().getId(),metric,window);
        var rows=db.getCollection(AcceptedRootQuotaAccounting.USAGE).find(session,UsageBucketIdentity.naturalKey(identity))
                .hintString(BUCKET_INDEX).limit(2).maxTime(5,TimeUnit.SECONDS).into(new ArrayList<>());
        require(rows.size()==1); // missing current bucket is unavailable, never inferred zero
        return UsageBucketIdentity.verifiedCount(identity,rows.getFirst());
    }
    private static WindowUsage window(long cap,long accepted,CalendarQuotaWindows.Window window) {
        long remaining=accepted>=cap?0:cap-accepted;
        return new WindowUsage(Long.toString(cap),Long.toString(accepted),Long.toString(remaining),
                window.startInclusive().toString(),window.endExclusive().toString());
    }

    static Document preparationMarker() {
        return new Document("_id",MARKER).append("state","PREPARATION_SCHEMA").append("schemaVersion",1)
                .append("usage",AcceptedRootQuotaAccounting.USAGE).append("bucketIdentityIndex",BUCKET_INDEX)
                .append("journal",JOURNAL).append("journalIdentityIndex",AcceptedRootPublication.EVENT_INDEX)
                .append("journalEventIndex","eventId_1")
                .append("delivery",DELIVERY).append("deliveryIdentityIndex",AcceptedRootPublication.DELIVERY_INDEX);
    }
    private void requireUniqueIndex(String collection,String name,Document keys) {
        int seen=0,matching=0;
        try(var cursor=db.getCollection(collection).listIndexes().maxTime(5,TimeUnit.SECONDS).iterator()) {
            while(cursor.hasNext()) {
                var index=cursor.next();
                require(++seen<=64);
                if(!name.equals(index.get("name"))) continue;
                require(index.get("key") instanceof Document existing
                        && new ArrayList<>(keys.entrySet()).equals(new ArrayList<>(existing.entrySet()))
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
    private static long nonnegative(Document doc,String key) {
        if(!(doc.get(key) instanceof Long n) || n<0) throw new ReadUnavailable();
        return n;
    }
    private static long positive(Document doc,String key) {
        long n=nonnegative(doc,key); require(n>0); return n;
    }
    private static void require(boolean condition) { if(!condition) throw new ReadUnavailable(); }
    private static final class ReadUnavailable extends RuntimeException {
        ReadUnavailable() { super("Quota usage read unavailable"); }
    }
}
