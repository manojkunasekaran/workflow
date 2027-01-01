package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.app.common.constant.ExecutionProtocol;
import com.app.common.enums.WorkflowStatus;
import com.app.common.graph.DurableLinearGraphValidator.Pin;
import com.app.common.model.quota.ExecutionQuotaPolicy.Pool;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Collation;
import org.bson.Document;
import org.bson.types.ObjectId;

import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.convert.MongoConverter;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Projections.include;

/**
 * Dormant actual mapped manual-root composition, deliberately not exposed as a
 * bean or API. Narrow published native-compatible deterministic MANUAL no-input ASYNC PRODUCTION only. No current
 * source writer/migration/key/worker activation and no external dispatch call.
 */
final class ManualRootAdmission {
    static final String VERSION_INDEX="org_workflow_version_unique";
    private static final Collation BINARY=Collation.builder().locale("simple").build();
    private final MongoClient client;
    private final String database;
    private final MongoConverter converter;
    private final MongoDatabase db;
    private final SourceAuthorityPreparation authority;
    private final AdmissionTransactionRunner runner;
    private final AcceptedRootPublication publication;
    private final AdmissionHmac hmac;

    ManualRootAdmission(MongoClient client,String database,Clock clock,
                        AdmissionTransactionRunner.Limits limits,byte[] stableKey) {
        this(new AdmissionHmac(stableKey),client,database,clock,limits);
    }

    ManualRootAdmission(AdmissionHmac sharedHmac,MongoClient client,String database,Clock clock,
                        AdmissionTransactionRunner.Limits limits) {
        this.client=Objects.requireNonNull(client);
        this.database=Objects.requireNonNull(database);
        converter=new MongoTemplate(client,database).getConverter();
        db=client.getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        authority=new SourceAuthorityPreparation(client,database);
        runner=new AdmissionTransactionRunner(client,clock,limits);
        publication=new AcceptedRootPublication(sharedHmac,client,database);
        hmac=Objects.requireNonNull(sharedHmac);
    }

    /** Bound context is supplied only by the authenticated server; request key is digested, never stored raw. */
    record Command(SourceAuthorityPreparation.BoundContext context,String workflowId,
                   Integer requestedVersion,String idempotencyKey) {
        Command {
            Objects.requireNonNull(context);
            if(!opaque(workflowId) || !canonical(workflowId) || !opaque(idempotencyKey)
                    || (requestedVersion!=null && requestedVersion<1))
                throw new IllegalArgumentException("Invalid manual admission request");
        }
        @Override public String toString(){ return "ManualRootCommand[redacted]"; }
    }

    enum Decision { ACCEPTED, REPLAYED, DENIED, CONFLICT, UNAVAILABLE, RECONCILIATION_REQUIRED }
    record Outcome(Decision decision,String executionId,Integer version) {}

    Outcome admit(Command command) {
        Objects.requireNonNull(command);
        var context=command.context();
        try {
            requireIndex(CollectionNames.ORGANIZATION_MEMBERSHIPS,SourceAuthorityPreparation.MEMBER_INDEX,
                    new Document("userId",1).append("organizationId",1),true);
            requireIndex(CollectionNames.WORKFLOW_VERSIONS,VERSION_INDEX,
                    new Document("organizationId",1).append("workflowDefinitionId",1).append("version",1),true);
            requireIndex(AcceptedRootQuotaAccounting.ADMISSIONS,"_id_",new Document("_id",1),false);
            requireIndex(AcceptedRootQuotaAccounting.ROOTS,"_id_",new Document("_id",1),false);
        } catch(RuntimeException unavailable) { return none(Decision.UNAVAILABLE); }
        // Verify the actual Spring-mapped graph reader against the same client/database.
        // No arbitrary resolver/alternate database, draft fallback or graph proof fixture.
        var resolver=MongoDurableGraphResolver.openVerified(client,database,converter,Duration.ofSeconds(5));
        if(resolver.isEmpty())return none(Decision.UNAVAILABLE);
        final String id,fingerprint;
        try {
            id=hmac.digest("manual-root-admission-v1",context.organization(),context.actor().toHexString(),command.idempotencyKey());
            fingerprint=hmac.digest("manual-root-fingerprint-v1",command.workflowId(),
                    command.requestedVersion()==null ? "CURRENT" : command.requestedVersion().toString());
        } catch(RuntimeException unavailable) { return none(Decision.UNAVAILABLE); }
        var result=runner.run((session,now)->execute(session,now,command,id,fingerprint,resolver.orElseThrow()));
        if(result instanceof AdmissionTransactionRunner.Committed<Outcome> committed) return committed.value();
        return none(result instanceof AdmissionTransactionRunner.Uncertain<?> ? Decision.RECONCILIATION_REQUIRED : Decision.UNAVAILABLE);
    }

    private Outcome execute(ClientSession session,Instant now,Command cmd,String id,String fingerprint,
                            MongoDurableGraphResolver resolver) {
        if(!ManagedAdmissionHmacPreparation.matchesRequired(session,db,hmac))return none(Decision.UNAVAILABLE);
        var context=cmd.context();
        String org=context.organization(),actorRef=context.actor().toHexString();
        if(!authority.hasCurrentOrganizationMember(session,context,now)) return none(Decision.DENIED);
        Document definition=definition(session,org,cmd.workflowId());
        if(definition==null) return none(Decision.DENIED);
        var admissions=db.getCollection(AcceptedRootQuotaAccounting.ADMISSIONS);
        Document prior=admissions.find(session,eq("_id",id)).first();
        if(prior!=null) {
            if(!org.equals(prior.get("organizationId")) || !actorRef.equals(prior.get("actorRef"))
                    || !"MANUAL_V1".equals(prior.get("originNamespace"))
                    || !Integer.valueOf(1).equals(prior.get("digestVersion"))) return none(Decision.DENIED);
            if(!fingerprint.equals(prior.get("fingerprint"))) return none(Decision.CONFLICT);
            if(!cmd.workflowId().equals(prior.get("workflowId")) || !cmd.workflowId().equals(prior.get("workflowDefinitionId"))
                    || !(prior.get("workflowVersion") instanceof Integer version) || version<1
                    || !(prior.get("rootExecutionId") instanceof String root)
                    || !"CHARGED".equals(prior.get("quotaState"))) return none(Decision.DENIED);
            var historical=resolveBinding(session,resolver,org,cmd.workflowId(),version);
            if(historical.isEmpty() || !historical.orElseThrow().matches(prior))return none(Decision.DENIED);
            // Historical immutable pin and exact admitted graph, never today's pointer. The publication
            // boundary permits only exact initial PENDING/QUEUED replay.
            var receipt=publication.chargeAndRecord(session,context.actor(),org,id,root,Pool.PRODUCTION,now);
            if(receipt.decision()!=AcceptedRootQuotaAccounting.Decision.ALREADY_CHARGED)
                throw new IllegalStateException("Unexpected replay charge");
            return new Outcome(Decision.REPLAYED,root,version);
        }
        if(!WorkflowStatus.PUBLISHED.name().equals(definition.get("status"))
                || !(definition.get("publishedVersion") instanceof Integer version) || version<1
                || (cmd.requestedVersion()!=null && !cmd.requestedVersion().equals(version))) return none(Decision.DENIED);
        // Graph compatibility and keyed immutable identity are proven BEFORE
        // inserting either provisional root/admission or attempting any quota charge.
        var resolved=resolveBinding(session,resolver,org,cmd.workflowId(),version);
        if(resolved.isEmpty())return none(Decision.DENIED);
        var graph=resolved.orElseThrow();

        String root=UUID.randomUUID().toString();
        Date time=Date.from(now);
        admissions.insertOne(session,graph.stamp(new Document("_id",id).append("organizationId",org)
                .append("originNamespace","MANUAL_V1").append("actorRef",actorRef).append("workflowId",cmd.workflowId())
                .append("fingerprint",fingerprint).append("digestVersion",1).append("rootExecutionId",root)
                .append("workflowDefinitionId",cmd.workflowId()).append("workflowVersion",version).append("pool","PRODUCTION")
                .append("quotaAccountingProtocol",1).append("quotaState","PREPARED").append("acceptedAt",time)));
        db.getCollection(AcceptedRootQuotaAccounting.ROOTS).insertOne(session,graph.stamp(new Document("_id",root)
                .append("organizationId",org).append("workflowId",cmd.workflowId()).append("workflowDefinitionId",cmd.workflowId())
                .append("workflowVersion",version).append("executionType","ASYNC").append("status","QUEUED").append("triggeredBy","MANUAL")
                .append("startTime",time).append("createdAt",time).append("updatedAt",time).append("createdBy",actorRef)
                .append("lastModifiedBy",actorRef).append("taskExecutionSummaries",List.of())
                .append("triggerInputs",new Document()).append("taskOutputs",new Document())
                .append(ExecutionProtocol.FIELD,ExecutionProtocol.NATIVE_DURABLE_V1)
                .append("admissionId",id).append("pool","PRODUCTION").append("wakeGeneration",0L).append("workerFence",0L)));
        var receipt=publication.chargeAndRecord(session,context.actor(),org,id,root,Pool.PRODUCTION,now);
        if(receipt.decision()!=AcceptedRootQuotaAccounting.Decision.CHARGED)
            throw new IllegalStateException("Unexpected new root replay");
        return new Outcome(Decision.ACCEPTED,root,version);
    }

    private Document definition(ClientSession session,String org,String id) {
        Object expected=ObjectId.isValid(id)?new ObjectId(id):id;
        var rows=db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS).find(session,
                        or(eq("_id",expected),eq("_id",id))).projection(include("_id","organizationId","status","publishedVersion"))
                .collation(BINARY).hintString("_id_").limit(2).maxTime(5,TimeUnit.SECONDS).into(new ArrayList<>());
        if(rows.size()!=1) return null;
        var row=rows.getFirst();
        if(!expected.equals(row.get("_id")) || !org.equals(row.get("organizationId"))) return null;
        Object status=row.get("status"),pointer=row.get("publishedVersion");
        return (WorkflowStatus.DRAFT.name().equals(status) && pointer==null)
                || (WorkflowStatus.PUBLISHED.name().equals(status) && pointer instanceof Integer v && v>0) ? row : null;
    }

    private java.util.Optional<NativeGraphBinding.Binding> resolveBinding(ClientSession session,
                            MongoDurableGraphResolver resolver,String org,String workflow,int version) {
        if(!resolver.isBoundTo(client,database))return java.util.Optional.empty();
        Pin pin=new Pin(org,workflow,version);
        return resolver.resolveSnapshot(session,pin).flatMap(snapshot->NativeGraphBinding.fromSnapshot(hmac,pin,snapshot));
    }

    private void requireIndex(String collection,String name,Document keys,boolean unique) {
        int count=0,matched=0;
        // Outside transaction by Mongo requirement; DDL freeze and restricted
        // administrative/runtime principals are deployment prerequisites.
        try(var indexes=db.getCollection(collection).listIndexes().maxTime(5,TimeUnit.SECONDS).iterator()) {
            while(indexes.hasNext()){
                if(++count>64) throw new IllegalStateException("Source schema unavailable");
                var row=indexes.next();
                if(!name.equals(row.get("name"))) continue;
                if(!(row.get("key") instanceof Document actual) || !new ArrayList<>(keys.entrySet()).equals(new ArrayList<>(actual.entrySet()))
                        || (unique && !Boolean.TRUE.equals(row.get("unique"))) || Boolean.TRUE.equals(row.get("sparse"))
                        || Boolean.TRUE.equals(row.get("hidden")) || row.containsKey("partialFilterExpression")
                        || row.containsKey("expireAfterSeconds") || (row.containsKey("collation")
                        && (!(row.get("collation") instanceof Document collation) || !"simple".equals(collation.get("locale")))))
                    throw new IllegalStateException("Source schema unavailable");
                matched++;
            }
        }
        if(matched!=1) throw new IllegalStateException("Source schema unavailable");
    }

    private static Outcome none(Decision decision){return new Outcome(decision,null,null);}
    private static boolean opaque(String value){return value!=null && value.matches("[A-Za-z0-9_-]{1,128}");}
    private static boolean canonical(String value){return !ObjectId.isValid(value) || value.equals(new ObjectId(value).toHexString());}
}
