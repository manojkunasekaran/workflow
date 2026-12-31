package com.app.persistence.admission;

import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Collation;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static com.app.persistence.admission.ManualAdmissionStore.*;
import static com.app.persistence.admission.TaskOccurrenceStore.OCCURRENCES;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Projections.include;

/**
 * QA-only, bounded read-only accepted-root cohort analytics. Current root and
 * occurrence status as of one primary snapshot, not historical event-time success.
 * No route, real capability mapping, audit reader, projection consumer or migration.
 */
final class TenantExecutionAnalytics {
    static final String WINDOW_INDEX="qa_analytics_admitted_window";
    static final String OCCURRENCE_INDEX="organizationId_1_rootExecutionId_1_ordinal_1";
    private static final Collation BINARY=Collation.builder().locale("simple").build();
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final Authorization authorization;
    private final Limits bounds;

    record Limits(int maxRoots,int pageSize,int maxOccurrences) {
        Limits {
            if(maxRoots<1||maxRoots>1000||pageSize<1||pageSize>64||maxOccurrences<1||maxOccurrences>4096)
                throw new IllegalArgumentException("Invalid analytics limits");
        }
    }
    @FunctionalInterface interface Authorization {
        boolean canRead(ClientSession session,String org,String actor);
    }
    record Query(String organizationId,String actorRef,Instant startUtc,Instant endUtc) {
        Query {
            if(!opaque(organizationId)||!opaque(actorRef)||startUtc==null||endUtc==null
                    ||!endUtc.isAfter(startUtc)||Duration.between(startUtc,endUtc).compareTo(Duration.ofDays(31))>0
                    ||startUtc.getNano()%1_000_000!=0||endUtc.getNano()%1_000_000!=0)
                throw new IllegalArgumentException("Invalid analytics window");
            // Mongo's Date precision is explicitly milliseconds; reject out-of-range inputs.
            Date.from(startUtc);Date.from(endUtc);
        }
        @Override public String toString(){return "AnalyticsQuery[redacted]";}
    }
    /** QA terminal is intentionally NOT business success. Occurrences belong to this accepted cohort. */
    record Snapshot(Instant startUtc,Instant endUtc,Instant evaluatedAtUtc,long acceptedProductionRoots,
                    long queuedRoots,long runningRoots,long nativeQaTerminalRoots,long fixtureQaTerminalRoots,
                    long fixtureQaCancelledRoots,long occurrenceRecords,long preparedOccurrences,
                    long nativeCiphertextOccurrences,long unknownOccurrences,long otherResultCommittedOccurrences) {}

    TenantExecutionAnalytics(MongoClient client,String database,Clock clock,AdmissionTransactionRunner.Limits txn,
                             Limits bounds,Authorization authorization) {
        if(database==null||!database.matches("wap_qa_native_source_[a-f0-9]{32}"))
            throw new IllegalArgumentException("Expected isolated analytics fixture");
        this.db=client.getDatabase(database).withReadPreference(ReadPreference.primary()).withReadConcern(ReadConcern.MAJORITY);
        this.runner=new AdmissionTransactionRunner(client,clock,txn);
        this.bounds=Objects.requireNonNull(bounds);
        this.authorization=Objects.requireNonNull(authorization);
    }

    Optional<Snapshot> read(Query query) {
        if(query==null) return Optional.empty();
        try {
            if(!ready()) return Optional.empty();
            var result=runner.run((s,now)->collect(s,query,now));
            if(result instanceof AdmissionTransactionRunner.Committed<Optional<Snapshot>> done && ready())
                return done.value();
        }catch(RuntimeException unavailable){/* fail closed, no query payload */}
        return Optional.empty();
    }

    private Optional<Snapshot> collect(ClientSession s,Query q,Instant now) {
        if(!authorization.canRead(s,q.organizationId(),q.actorRef())) return Optional.empty();
        String org=q.organizationId();
        Date start=Date.from(q.startUtc()),end=Date.from(q.endUtc());
        if(q.endUtc().isAfter(now)) return Optional.empty(); // fixture historical/cohort bounds only
        long accepted=0,queued=0,running=0,nativeQa=0,fixtureQa=0,cancelled=0,attempts=0,prepared=0,encrypted=0,unknown=0,otherResults=0;
        Date afterTime=null;String afterId=null;
        var rootIds=new HashSet<String>();
        while(true) {
            Bson filter=and(eq("organizationId",org),gte("acceptedAt",start),lt("acceptedAt",end));
            if(afterTime!=null) filter=and(filter,or(gt("acceptedAt",afterTime),and(eq("acceptedAt",afterTime),gt("_id",afterId))));
            var page=db.getCollection(ADMISSIONS).find(s,filter)
                    .projection(include("_id","organizationId","acceptedAt","rootExecutionId","workflowId","workflowDefinitionId","workflowVersion","pool","originNamespace","digestVersion"))
                    .sort(new Document("acceptedAt",1).append("_id",1)).collation(BINARY).hintString(WINDOW_INDEX)
                    .limit(bounds.pageSize()).maxTime(2000,TimeUnit.MILLISECONDS).into(new ArrayList<>());
            for(var row:page) {
                if(++accepted>bounds.maxRoots() || !(row.get("_id") instanceof String id)||!id.matches("[0-9a-f]{64}")
                        || !org.equals(row.get("organizationId"))||!(row.get("acceptedAt") instanceof Date time)
                        ||time.before(start)||!time.before(end)||!(row.get("rootExecutionId") instanceof String root)||!opaque(root)
                        ||!rootIds.add(root)||!(row.get("workflowId") instanceof String workflow)||!opaque(workflow)
                        ||!workflow.equals(row.get("workflowDefinitionId"))
                        ||!(row.get("workflowVersion") instanceof Integer version)||version<1
                        ||!Integer.valueOf(1).equals(row.get("digestVersion"))||!"PRODUCTION".equals(row.get("pool"))
                        || !("MANUAL_V1".equals(row.get("originNamespace"))||"MCP_EMPTY_V1".equals(row.get("originNamespace")))) return Optional.empty();
                if(afterTime!=null&&(time.before(afterTime)||(time.equals(afterTime)&&id.compareTo(afterId)<=0))) return Optional.empty();
                afterTime=time;afterId=id;
                var rootRow=db.getCollection(ROOTS).find(s,and(eq("_id",root),eq("organizationId",org),eq("admissionId",id)))
                        .projection(include("_id","organizationId","admissionId","workflowId","workflowDefinitionId","workflowVersion","pool","status"))
                        .collation(BINARY).hintString("_id_").maxTime(2000,TimeUnit.MILLISECONDS).first();
                if(rootRow==null||!root.equals(rootRow.get("_id"))||!org.equals(rootRow.get("organizationId"))||!id.equals(rootRow.get("admissionId"))
                        ||!workflow.equals(rootRow.get("workflowId"))||!workflow.equals(rootRow.get("workflowDefinitionId"))
                        ||!Integer.valueOf(version).equals(rootRow.get("workflowVersion"))||!"PRODUCTION".equals(rootRow.get("pool"))
                        ||!(rootRow.get("status") instanceof String status)) return Optional.empty();
                switch(status) {
                    case "QUEUED" -> queued++;
                    case "RUNNING" -> running++;
                    case "NATIVE_PROOF_COMPLETED" -> nativeQa++;
                    case "FIXTURE_COMPLETED" -> fixtureQa++;
                    case "FIXTURE_CANCELLED_BEFORE_DISPATCH" -> cancelled++;
                    default -> { return Optional.empty(); }
                }
                // Cohort occurrence states are counted from canonical occurrence rows,
                // never journal or delivery records. Pull no payload/envelope/inputs.
                var rows=db.getCollection(OCCURRENCES).find(s,and(eq("organizationId",org),eq("rootExecutionId",root)))
                        .projection(include("_id","organizationId","rootExecutionId","admissionId","workflowDefinitionId","workflowVersion","ordinal","state","nativeEvidenceKind","nativeTerminalAt"))
                        .sort(new Document("ordinal",1)).collation(BINARY).hintString(OCCURRENCE_INDEX)
                        .limit(Math.min(65,bounds.maxOccurrences()+1)).maxTime(2000,TimeUnit.MILLISECONDS).into(new ArrayList<>());
                if(rows.size()>64) return Optional.empty();
                long before=-1, rowNativeTerminal=0;
                for(var attempt:rows) {
                    if(++attempts>bounds.maxOccurrences()||!org.equals(attempt.get("organizationId"))||!root.equals(attempt.get("rootExecutionId"))
                            ||!id.equals(attempt.get("admissionId"))||!workflow.equals(attempt.get("workflowDefinitionId"))
                            ||!Integer.valueOf(version).equals(attempt.get("workflowVersion"))
                            ||!(attempt.get("ordinal") instanceof Long ordinal)||ordinal<0||ordinal<=before
                            ||!(root+":"+ordinal).equals(attempt.get("_id"))||!(attempt.get("state") instanceof String state)) return Optional.empty();
                    before=ordinal;
                    switch(state) {
                        case "PREPARED" -> prepared++;
                        case "NATIVE_CIPHERTEXT_STAGED" -> {
                            if(!"NATIVE_HASH_CIPHERTEXT_PROOF_V1".equals(attempt.get("nativeEvidenceKind"))) return Optional.empty();
                            encrypted++;
                            if(attempt.containsKey("nativeTerminalAt")) {
                                if(!(attempt.get("nativeTerminalAt") instanceof Date)) return Optional.empty();
                                rowNativeTerminal++;
                            }
                        }
                        case "OUTCOME_UNKNOWN" -> unknown++;
                        case "RESULT_COMMITTED" -> fixtureResults++;
                        default -> { return Optional.empty(); }
                    }
                }
                if(("NATIVE_PROOF_COMPLETED".equals(status)&&rowNativeTerminal!=1)
                        ||(!"NATIVE_PROOF_COMPLETED".equals(status)&&rowNativeTerminal!=0)) return Optional.empty();
            }
            if(page.size()<bounds.pageSize()) break;
        }
        return Optional.of(new Snapshot(q.startUtc(),q.endUtc(),now,accepted,queued,running,nativeQa,fixtureQa,cancelled,
                attempts,prepared,encrypted,unknown,fixtureResults));
    }

    static Document windowKeys(){return new Document("organizationId",1).append("acceptedAt",1).append("_id",1);}
    private boolean ready() {
        return exactIndex(ADMISSIONS,WINDOW_INDEX,windowKeys(),false)
                && exactIndex(OCCURRENCES,OCCURRENCE_INDEX,new Document("organizationId",1).append("rootExecutionId",1).append("ordinal",1),true);
    }
    private boolean exactIndex(String collection,String name,Document keys,boolean unique) {
        int scanned=0,found=0;
        try(var cursor=db.getCollection(collection).listIndexes().maxTime(2000,TimeUnit.MILLISECONDS).iterator()) {
            while(cursor.hasNext()) {
                if(++scanned>64) return false;
                var idx=cursor.next();
                if(!name.equals(idx.get("name"))||!(idx.get("key") instanceof Document actual)) continue;
                if(new ArrayList<>(keys.entrySet()).equals(new ArrayList<>(actual.entrySet()))
                        &&(!unique||Boolean.TRUE.equals(idx.get("unique")))
                        &&!idx.containsKey("partialFilterExpression")&&!idx.containsKey("expireAfterSeconds")&&!Boolean.TRUE.equals(idx.get("sparse"))
                        &&!Boolean.TRUE.equals(idx.get("hidden"))&&(!idx.containsKey("collation")||
                        (idx.get("collation") instanceof Document collation&&"simple".equals(collation.get("locale"))))) found++;
            }
        }
        return found==1;
    }
    private static boolean opaque(String value){return value!=null&&value.matches("[A-Za-z0-9_-]{1,128}");}
}
