package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.app.persistence.admission.McpServicePrincipalVerifier.*;
import com.mongodb.*;
import com.mongodb.client.*;
import com.mongodb.client.model.Collation;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.app.persistence.admission.MongoMcpGrantLookup.*;
import static com.app.persistence.admission.MongoMcpTenantCatalog.*;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.inc;

/** Dormant product discovery boundary; no service issuer, migration, bean, route, invocation or ambient organization context.
 * Requires coordinated service source and immutable catalog writer readiness before activation.
 */
final class McpCatalogAccessStore {
    private static final String JOURNAL=AcceptedRootPublication.JOURNAL, DELIVERY=AcceptedRootPublication.DELIVERY;
    private static final String MARKER="mcp-catalog-access-schema-v1";
    private static final Collation BINARY=Collation.builder().locale("simple").build();
    private final MongoDatabase db;
    private final MongoMcpGrantLookup grants;
    private final MongoMcpTenantCatalog catalog;
    private final AdmissionTransactionRunner runner;
    private final ScopedSourceWriteFence sourceFence;
    private final AdmissionHmac hmac;
    private final Clock clock;

    McpCatalogAccessStore(MongoClient client,String database,Clock clock,
                          AdmissionTransactionRunner.Limits limits,byte[] key){
        db=Objects.requireNonNull(client).getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        this.clock=Objects.requireNonNull(clock);
        grants=new MongoMcpGrantLookup(client,db);catalog=new MongoMcpTenantCatalog(client,db);
        runner=new AdmissionTransactionRunner(client,clock,limits);hmac=new AdmissionHmac(key);
        sourceFence=new ScopedSourceWriteFence(client,database);
    }
    record Request(String token,String afterName,UUID operationId,int limit){
        @Override public String toString(){return "McpCatalogAccessRequest[redacted]";}
    }
    private record Authorized(Principal principal,McpTenantDiscovery.Page page){}

    /** Operation ID is a server-generated single-use attempt identity. Commit evidence authorizes projection,
     * not actual network delivery. Unknown commits never disclose or replay data.
     */
    Optional<McpTenantDiscovery.Page> discover(Request request){
        if(request==null || request.operationId()==null || request.limit()<1 || request.limit()>20
                || (request.afterName()!=null&&!McpTenantDiscovery.validName(request.afterName())))return Optional.empty();
        try{
            if(!indexesReady())return Optional.empty();
            var result=runner.run((session,now)->execute(session,request,now));
            if(!(result instanceof AdmissionTransactionRunner.Committed<Authorized> committed))return Optional.empty();
            Authorized auth=committed.value();
            var fresh=new McpServicePrincipalVerifier(grants,clock).verify(request.token(),Scope.DISCOVER);
            if(fresh.isEmpty()||!McpServicePrincipalVerifier.sameAuthority(auth.principal(),fresh.get())
                    ||!clock.instant().isBefore(auth.principal().expiresAt()) || !indexesReady())return Optional.empty();
            return Optional.of(auth.page());
        }catch(RuntimeException denied){return Optional.empty();}
    }
    private Authorized execute(ClientSession session,Request request,Instant now){
        require(preparationMarker().equals(db.getCollection(AcceptedRootPublication.SCHEMA).find(session,eq("_id",MARKER)).first()));
        String digest=McpServicePrincipalVerifier.digestForLookup(request.token()).orElseThrow(McpCatalogAccessStore::unavailable);
        var verifier=new McpServicePrincipalVerifier(d->grants.findInTransaction(session,d),clock);
        Principal p=verifier.verify(request.token(),Scope.DISCOVER).orElseThrow(McpCatalogAccessStore::unavailable);
        String org=p.organizationId(),credential=p.credentialId(),subject=p.subjectId();
        var snapshot=new AtomicReference<McpTenantDiscovery.CatalogSnapshot>();
        var discovery=new McpTenantDiscovery(verifier,(principal,cursor,limit)->{
            require(McpServicePrincipalVerifier.sameAuthority(p,principal)&&Objects.equals(request.afterName(),cursor)
                    &&limit==request.limit()+1);
            var page=catalog.findEmptyInputPageInTransaction(session,principal,cursor,limit);
            require(snapshot.compareAndSet(null,page));return page;
        });
        var page=discovery.discover(request.token(),request.afterName(),request.limit()).orElseThrow(McpCatalogAccessStore::unavailable);
        String eventKey=hmac.digest("mcp-catalog-read-v1",org,credential,subject,request.operationId().toString());
        require(db.getCollection(JOURNAL).find(session,and(eq("partitionType","VERIFIED_ORG"),eq("partitionScopeId",org),
                eq("operationEventKey",eventKey))).hintString(AcceptedRootPublication.EVENT_INDEX)
                .limit(1).maxTime(1500,TimeUnit.MILLISECONDS).first()==null);

        // Serialize against all coordinated tenant source writers. READY must never be provisioned by this store.
        sourceFence.fenceOrganizationAdmission(session,org);
        touch(session,TOKENS,and(eq("_id",digest),eq("organizationId",org),eq("credentialId",credential),
                eq("credentialRevision",p.credentialRevision()),eq("revoked",false)),"discoverySequence");
        touch(session,CREDENTIALS,and(eq("_id",credential),eq("organizationId",org),eq("subjectId",subject),
                eq("revision",p.credentialRevision()),eq("policyRevision",p.policyRevision()),
                eq("currentDigest",digest),eq("enabled",true)),"discoverySequence");
        touch(session,ORGANIZATIONS,and(eq("_id",org),eq("revision",p.policyRevision()),eq("enabled",true),
                eq("inboundEnabled",true)),"discoverySequence");
        touch(session,SUBJECTS,and(eq("_id",org+":"+subject),eq("organizationId",org),eq("subjectId",subject),
                eq("enabled",true)),"discoverySequence");
        touch(session,READY,and(eq("_id",org),eq("ready",true),eq("discoveryFenceReady",true)),"discoverySequence");
        // The lookahead row is part of the authorized boundary. Every registration and definition
        // is fenced; immutable snapshot writing and inserts/deletes must share the tenant guard.
        for(var row:snapshot.get().rows()){
            int pin=Math.toIntExact(row.publishedVersion());
            touch(session,ACTIVE,and(eq("organizationId",org),eq("toolName",row.registrationName()),
                    eq("workflowDefinitionId",row.workflowId()),eq("pinnedVersion",pin),eq("active",true)),"discoverySequence");
            // Actual existing workflow definition does not have the staged discovery counter; the
            // shared source guard must serialize all writers, so don't pollute domain documents.
        }
        Instant authorized=clock.instant();require(authorized.isBefore(p.expiresAt()));
        String event=UUID.randomUUID().toString();Date time=Date.from(authorized);
        db.getCollection(JOURNAL).insertOne(session,new Document("_id",event).append("eventId",event)
                .append("schemaVersion",1).append("partitionType","VERIFIED_ORG").append("partitionScopeId",org)
                .append("organizationId",org).append("operationEventKey",eventKey).append("operationId",event)
                .append("correlationId",event).append("domain","MCP").append("action","MCP_CATALOG_ACCESS_AUTHORIZED")
                .append("source","MCP").append("producer","mcp-catalog-access").append("actorKind","SERVICE_PRINCIPAL")
                .append("actorRef",credential).append("resourceType","MCP_TENANT_CATALOG").append("resourceId",org)
                .append("outcome","ACCEPTED").append("policyVersion",p.policyRevision())
                .append("occurredAt",time).append("recordedAt",time));
        db.getCollection(DELIVERY).insertOne(session,new Document("_id",event).append("schemaVersion",1)
                .append("partitionType","VERIFIED_ORG").append("partitionScopeId",org).append("eventId",event)
                .append("sinkId","CANONICAL_PROJECTION").append("status","PENDING").append("dueAt",time)
                .append("attempts",0L).append("publisherFence",0L));
        require(clock.instant().isBefore(p.expiresAt())&&indexesReady());
        return new Authorized(p,page);
    }
    private void touch(ClientSession session,String collection,Bson filter,String counter){
        var rows=db.getCollection(collection).find(session,filter).collation(BINARY).limit(2)
                .maxTime(1500,TimeUnit.MILLISECONDS).into(new ArrayList<>());
        require(rows.size()==1);
        Document row=rows.getFirst();long serial=counter(row,counter,0);
        Bson cas=and(filter,eq("_id",row.get("_id")),eq(counter,serial));
        require(db.getCollection(collection).updateOne(session,cas,inc(counter,1L),
                new com.mongodb.client.model.UpdateOptions().collation(BINARY)).getModifiedCount()==1);
    }
    private static long counter(Document row,String field,long min){
        if(!(row.get(field) instanceof Long n)||n<min||n==Long.MAX_VALUE)throw unavailable();return n;
    }
    private boolean indexesReady(){
        return catalog.indexesReadyForDiscovery()
                &&exactUnique(catalog.indexes(JOURNAL),AcceptedRootPublication.EVENT_INDEX,new Document("partitionType",1)
                        .append("partitionScopeId",1).append("operationEventKey",1))
                &&exactUnique(catalog.indexes(JOURNAL),"eventId_1",new Document("eventId",1))
                &&exactUnique(catalog.indexes(DELIVERY),AcceptedRootPublication.DELIVERY_INDEX,new Document("partitionType",1)
                        .append("partitionScopeId",1).append("eventId",1).append("sinkId",1));
    }
    static Document preparationMarker(){
        return new Document("_id",MARKER).append("state","PREPARATION_SCHEMA").append("schemaVersion",1)
                .append("catalog",ACTIVE).append("nameIndex",NAME_INDEX).append("workflowIndex",WORKFLOW_INDEX)
                .append("versionIndex",VERSION_INDEX).append("journal",JOURNAL).append("delivery",DELIVERY);
    }
    private static void require(boolean ok){if(!ok)throw unavailable();}
    private static IllegalStateException unavailable(){return new IllegalStateException("MCP catalog access unavailable");}
}
