package com.app.persistence.mcp;

import com.app.common.constant.CollectionNames;
import com.app.common.model.mcp.McpServicePrincipalVerifier;
import com.app.common.model.mcp.McpServicePrincipalVerifier.Principal;
import com.app.common.model.mcp.McpServicePrincipalVerifier.Scope;
import com.app.common.model.mcp.McpTenantDiscovery;
import com.mongodb.*;
import com.mongodb.client.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import static com.app.persistence.mcp.MongoMcpGrantLookup.*;
import static com.app.persistence.mcp.MongoMcpTenantCatalog.*;
import static com.app.persistence.mcp.MongoMcpInvocationFence.FENCE_READY;
import static com.mongodb.client.model.Filters.*;

/** Dormant catalog read fence, caller-owned transaction. A proof alone permits no disclosure. */
public final class MongoMcpDiscoveryFence {
    private final MongoMcpGrantLookup grants;
    private final MongoMcpTenantCatalog catalog;
    private final MongoMcpInvocationFence mutable;
    private final Clock clock;
    public MongoMcpDiscoveryFence(MongoClient client,MongoDatabase db,Clock clock){
        this.grants=new MongoMcpGrantLookup(client,db);
        this.catalog=new MongoMcpTenantCatalog(client,db);
        this.mutable=new MongoMcpInvocationFence(client,db,clock);
        this.clock=Objects.requireNonNull(clock);
    }
    public static final class Proof {
        private final Principal principal;
        private final McpTenantDiscovery.Page page;
        private Proof(Principal principal,McpTenantDiscovery.Page page){this.principal=principal;this.page=page;}
        public Principal principal(){return principal;}
        public McpTenantDiscovery.Page page(){return page;}
        @Override public String toString(){return "McpDiscoveryProof[redacted]";}
    }
    /** No commit, no cached credential, no raw cursor or name in durable event. */
    public Proof verifyAndFence(ClientSession session,String token,String afterName,int limit) {
        if(session==null || !session.hasActiveTransaction() || limit<1 || limit>20)throw unavailable();
        TransactionOptions tx=session.getTransactionOptions();
        if(!ReadPreference.primary().equals(tx.getReadPreference()) || !ReadConcern.SNAPSHOT.equals(tx.getReadConcern())
                || !WriteConcern.MAJORITY.withJournal(true).equals(tx.getWriteConcern()) || !catalog.invocationIndexesReady())
            throw unavailable();
        String digest=McpServicePrincipalVerifier.digestForLookup(token).orElseThrow(MongoMcpDiscoveryFence::unavailable);
        var verifier=new McpServicePrincipalVerifier(d->grants.findInTransaction(session,d),clock);
        Principal principal=verifier.verify(token,Scope.DISCOVER).orElseThrow(MongoMcpDiscoveryFence::unavailable);
        AtomicReference<McpTenantDiscovery.CatalogSnapshot> snapshot=new AtomicReference<>();
        var discovery=new McpTenantDiscovery(verifier,(p,c,n)->{
            if(!principal.organizationId().equals(p.organizationId()) || !Objects.equals(afterName,c) || n!=limit+1)
                throw unavailable();
            var rows=catalog.findEmptyInputPageInTransaction(session,p,c,n);
            if(!snapshot.compareAndSet(null,rows))throw unavailable();
            return rows;
        });
        var page=discovery.discover(token,afterName,limit).orElseThrow(MongoMcpDiscoveryFence::unavailable);
        String org=principal.organizationId(),credential=principal.credentialId(),subject=principal.subjectId();
        mutable.touch(session,TOKENS,and(eq("_id",digest),eq("organizationId",org),eq("credentialId",credential),
                eq("credentialRevision",principal.credentialRevision()),eq("revoked",false)));
        mutable.touch(session,CREDENTIALS,and(eq("_id",credential),eq("organizationId",org),eq("subjectId",subject),
                eq("revision",principal.credentialRevision()),eq("policyRevision",principal.policyRevision()),
                eq("currentDigest",digest),eq("enabled",true)));
        mutable.touch(session,ORGANIZATIONS,and(eq("_id",org),eq("revision",principal.policyRevision()),
                eq("enabled",true),eq("inboundEnabled",true)));
        mutable.touch(session,SUBJECTS,and(eq("_id",org+":"+subject),eq("organizationId",org),eq("subjectId",subject),eq("enabled",true)));
        // All actual publication/readiness writers MUST coordinate this shared guard, including
        // inserts/deletes outside the page. This QA proof does not enable a production writer.
        mutable.touch(session,READY,and(eq("_id",org),eq("ready",true),eq(FENCE_READY,true)));
        for(var row:snapshot.get().rows()) {
            int pin=Math.toIntExact(row.publishedVersion());
            mutable.touch(session,ACTIVE,and(eq("organizationId",org),eq("toolName",row.registrationName()),
                    eq("workflowDefinitionId",row.workflowId()),eq("pinnedVersion",pin),eq("active",true)));
            mutable.touch(session,CollectionNames.WORKFLOW_DEFINITIONS,and(eq("_id",row.workflowId()),eq("organizationId",org),
                    eq("status","PUBLISHED"),eq("publishedVersion",pin)));
        }
        if(!clock.instant().isBefore(principal.expiresAt()) || !catalog.invocationIndexesReady())throw unavailable();
        return new Proof(principal,page);
        // Caller must abort on any exception and cannot catch partial fence then commit.
        // Mongo conflict labels deliberately propagate to the owned transaction runner.
    }
    private static IllegalStateException unavailable(){return new IllegalStateException("MCP catalog access unavailable");}
}
