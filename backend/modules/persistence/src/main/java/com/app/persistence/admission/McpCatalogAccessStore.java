package com.app.persistence.admission;

import com.app.common.model.mcp.McpServicePrincipalVerifier;
import com.app.common.model.mcp.McpServicePrincipalVerifier.Principal;
import com.app.common.model.mcp.McpServicePrincipalVerifier.Scope;
import com.app.common.model.mcp.McpTenantDiscovery;
import com.app.persistence.mcp.MongoMcpDiscoveryFence;
import com.app.persistence.mcp.MongoMcpGrantLookup;
import com.mongodb.*;
import com.mongodb.client.*;
import org.bson.Document;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import static com.mongodb.client.model.Filters.*;
import static com.app.persistence.admission.ManualAdmissionStore.JOURNAL;
import static com.app.persistence.admission.ManualAdmissionStore.DELIVERY;

/** Dormant store-owned DISCOVER authorization audit. Single-use operation; no implementation of public transport. */
public final class McpCatalogAccessStore {
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final MongoMcpDiscoveryFence fence;
    private final McpServicePrincipalVerifier freshVerifier;
    private final AdmissionHmac hmac;
    private final Clock clock;
    public McpCatalogAccessStore(MongoClient client,String database,Clock clock,
                                AdmissionTransactionRunner.Limits limits,byte[] hmacKey){
        this.db=Objects.requireNonNull(client).getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        this.clock=Objects.requireNonNull(clock);
        this.runner=new AdmissionTransactionRunner(client,clock,limits);
        this.fence=new MongoMcpDiscoveryFence(client,db,clock);
        this.freshVerifier=new McpServicePrincipalVerifier(new MongoMcpGrantLookup(client,db),clock);
        this.hmac=new AdmissionHmac(hmacKey);
    }
    public record Request(String token,String cursor,String operationKey,int limit) {
        @Override public String toString(){return "McpCatalogAccessRequest[redacted]";}
    }
    public Optional<McpTenantDiscovery.Page> discover(Request request) {
        if(request==null || request.operationKey()==null || !request.operationKey().matches("[A-Za-z0-9_-]{16,64}")
                || request.limit()<1 || request.limit()>20
                || (request.cursor()!=null && !request.cursor().matches("[A-Za-z0-9_.-]{1,64}"))) return Optional.empty();
        try {
            var result=runner.runDeciding((session,now)-> {
                var proof=fence.verifyAndFence(session,request.token(),request.cursor(),request.limit());
                Principal p=proof.principal();String org=p.organizationId();
                // Scope is from current verified grant, not caller identity. No raw operation key
                // or cursor or listing contents persisted. Key cannot renew data on replay.
                String event=hmac.digest("mcp-catalog-access-single-use-v1",org,p.credentialId(),p.subjectId(),request.operationKey());
                if(db.getCollection(JOURNAL).find(session,eq("_id",event)).projection(new Document("_id",1)).first()!=null)
                    return new AdmissionTransactionRunner.Rollback<Optional<MongoMcpDiscoveryFence.Proof>>(Optional.empty());
                Instant authorizedAt=clock.instant();
                if(!authorizedAt.isBefore(p.expiresAt()))
                    return new AdmissionTransactionRunner.Rollback<Optional<MongoMcpDiscoveryFence.Proof>>(Optional.empty());
                Date time=Date.from(authorizedAt);
                db.getCollection(JOURNAL).insertOne(session,new Document("_id",event).append("eventId",event).append("schemaVersion",1)
                        .append("partitionType","VERIFIED_ORG").append("partitionScopeId",org).append("organizationId",org)
                        .append("operationEventKey",event).append("operationId",event).append("correlationId",event)
                        .append("domain","MCP").append("action","MCP_CATALOG_ACCESS_AUTHORIZED").append("source","MCP")
                        .append("producer","mcp_catalog_access_store").append("actorKind","SERVICE_PRINCIPAL")
                        .append("actorRef",p.credentialId()).append("mcpSubjectId",p.subjectId())
                        .append("resourceType","MCP_TENANT_CATALOG").append("resourceId",org)
                        .append("credentialRevision",p.credentialRevision()).append("policyVersion",p.policyRevision())
                        .append("outcome","ACCEPTED").append("occurredAt",time).append("recordedAt",time));
                db.getCollection(DELIVERY).insertOne(session,new Document("_id",event).append("schemaVersion",1)
                        .append("partitionType","VERIFIED_ORG").append("partitionScopeId",org).append("eventId",event)
                        .append("sinkId","CANONICAL_PROJECTION").append("status","PENDING").append("dueAt",time)
                        .append("attempts",0L).append("publisherFence",0L));
                if(!clock.instant().isBefore(p.expiresAt()))
                    return new AdmissionTransactionRunner.Rollback<Optional<MongoMcpDiscoveryFence.Proof>>(Optional.empty());
                return new AdmissionTransactionRunner.Commit<>(Optional.of(proof));
            });
            if(!(result instanceof AdmissionTransactionRunner.Committed<Optional<MongoMcpDiscoveryFence.Proof>> committed)
                    || committed.value().isEmpty())return Optional.empty();
            var proof=committed.value().orElseThrow();
            // Audit linearizes authorization at commit, not bytes delivered. Recheck fresh grant;
            // if revoked or uncertain after commit, withhold values; committed event remains true.
            var current=freshVerifier.verify(request.token(),Scope.DISCOVER);
            if(current.isEmpty() || !same(proof.principal(),current.get())
                    || !clock.instant().isBefore(proof.principal().expiresAt()))return Optional.empty();
            return Optional.of(proof.page());
        } catch(RuntimeException denied){return Optional.empty();}
    }
    private static boolean same(Principal a,Principal b){
        return a.organizationId().equals(b.organizationId())&&a.credentialId().equals(b.credentialId())
                &&a.subjectId().equals(b.subjectId())&&a.credentialRevision()==b.credentialRevision()
                &&a.policyRevision()==b.policyRevision()&&a.expiresAt().equals(b.expiresAt())
                &&a.scopes().equals(b.scopes());
    }
}
