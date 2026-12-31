package com.app.persistence.mcp;

import com.app.common.constant.CollectionNames;
import com.app.common.model.mcp.McpServicePrincipalVerifier;
import com.app.common.model.mcp.McpServicePrincipalVerifier.Principal;
import com.app.common.model.mcp.McpTenantInvocation;
import com.mongodb.*;
import com.mongodb.client.*;
import com.mongodb.client.model.Collation;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.time.Clock;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static com.app.persistence.mcp.MongoMcpGrantLookup.*;
import static com.app.persistence.mcp.MongoMcpTenantCatalog.*;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Projections.include;
import static com.mongodb.client.model.Updates.inc;

/**
 * Proof-only transaction boundary. A successful result is NOT a permission to create a root,
 * charge quota, dispatch, execute or disclose metadata. No bean/route, no implicit migration.
 * A future atomic admission store must use the same transaction and trusted writer protocol.
 */
public final class MongoMcpInvocationFence {
    static final String FENCE = "invocationFence";
    static final String FENCE_READY = "invocationReady";
    static final TransactionOptions SNAPSHOT = TransactionOptions.builder()
            .readPreference(ReadPreference.primary()).readConcern(ReadConcern.SNAPSHOT)
            .writeConcern(WriteConcern.MAJORITY.withJournal(true))
            .maxCommitTime(2L,TimeUnit.SECONDS).build();
    private static final Collation BINARY = Collation.builder().locale("simple").build();
    private static final long QUERY_MS = 1500;
    private final MongoDatabase db;
    private final MongoMcpGrantLookup grants;
    private final MongoMcpTenantCatalog catalog;
    private final Clock clock;

    public MongoMcpInvocationFence(MongoClient client, MongoDatabase database, Clock clock) {
        db = Objects.requireNonNull(database).withReadPreference(ReadPreference.primary());
        grants = new MongoMcpGrantLookup(client,db);
        catalog = new MongoMcpTenantCatalog(client,db);
        this.clock = Objects.requireNonNull(clock);
    }

    /** Redacted proof; not a transport result, admission authorization or replayable token. */
    public static final class Proof {
        private final Principal principal;
        private final String workflow;
        private final long pin;
        private Proof(McpTenantInvocation.Candidate candidate) {
            principal = candidate.principal();
            workflow = candidate.workflowId();
            pin = candidate.publishedVersion();
        }
        public Principal principal() { return principal; }
        public String workflow() { return workflow; }
        public long pin() { return pin; }
        @Override public String toString() { return "McpInvocationFenceProof[redacted]"; }
    }

    /**
     * Within a caller-owned, fresh primary snapshot/majority transaction, re-read token,
     * grant and exact catalog instead of accepting a previous preflight. Write bounded
     * counters on every mutable authorization/publication row to force a write conflict
     * with concurrent revocation, republishing or readiness/catalog changes.
     *
     * Any invalid/malformed/unavailable/conflicting input aborts the caller's entire
     * transaction. A proof alone is not committed admission; do not commit a fence-only
     * transaction in real use, do not retry the body automatically, never cache proof.
     */
    public Proof verifyAndFence(ClientSession session, String token, String toolName) {
        if (session == null || !session.hasActiveTransaction()) throw unavailable();
        try {
            TransactionOptions tx = session.getTransactionOptions();
            if (!ReadPreference.primary().equals(tx.getReadPreference())
                    || !ReadConcern.SNAPSHOT.equals(tx.getReadConcern())
                    || !WriteConcern.MAJORITY.withJournal(true).equals(tx.getWriteConcern()))
                throw unavailable();
            if (!catalog.invocationIndexesReady()) throw unavailable();
            String digest = McpServicePrincipalVerifier.digestForLookup(token).orElseThrow(MongoMcpInvocationFence::unavailable);
            var verifier = new McpServicePrincipalVerifier(d -> grants.findInTransaction(session,d),clock);
            var invocation = new McpTenantInvocation(verifier,(p,n) -> catalog.findExactInTransaction(session,p,n));
            var candidate = invocation.preflight(token,toolName).orElseThrow(MongoMcpInvocationFence::unavailable);
            Principal principal = candidate.principal();
            String org = principal.organizationId(), credential = principal.credentialId(), subject = principal.subjectId();
            // All mutable source tuples were validated in the same snapshot above.
            touch(session,TOKENS,and(eq("_id",digest),eq("organizationId",org),eq("credentialId",credential),
                    eq("credentialRevision",principal.credentialRevision()),eq("revoked",false)));
            touch(session,CREDENTIALS,and(eq("_id",credential),eq("organizationId",org),eq("subjectId",subject),
                    eq("revision",principal.credentialRevision()),eq("policyRevision",principal.policyRevision()),
                    eq("currentDigest",digest),eq("enabled",true)));
            touch(session,ORGANIZATIONS,and(eq("_id",org),eq("revision",principal.policyRevision()),
                    eq("enabled",true),eq("inboundEnabled",true)));
            touch(session,SUBJECTS,and(eq("_id",org+":"+subject),eq("organizationId",org),eq("subjectId",subject),
                    eq("enabled",true)));
            int pin = Math.toIntExact(candidate.publishedVersion());
            touch(session,READY,and(eq("_id",org),eq("ready",true),eq(FENCE_READY,true)));
            touch(session,ACTIVE,and(eq("organizationId",org),eq("toolName",toolName),
                    eq("workflowDefinitionId",candidate.workflowId()),eq("pinnedVersion",pin),eq("active",true)));
            // Mutable definition pointer, not an immutable workflow-version snapshot.
            touch(session,CollectionNames.WORKFLOW_DEFINITIONS,and(eq("_id",candidate.workflowId()),eq("organizationId",org),
                    eq("status","PUBLISHED"),eq("publishedVersion",pin)));
            if (!clock.instant().isBefore(principal.expiresAt()) || !catalog.invocationIndexesReady())
                throw unavailable();
            return new Proof(candidate);
        } catch (RuntimeException denied) {
            // A partial counter update must never be committed by a caller that catches denial.
            try { if (session.hasActiveTransaction()) session.abortTransaction(); }
            catch (RuntimeException abortUncertain) { /* Caller must close/discard this session. */ }
            throw unavailable();
        }
    }

    private void touch(ClientSession session,String collection,Bson validatedTuple) {
        List<Document> matches = db.getCollection(collection).find(session,validatedTuple)
                .projection(include("_id",FENCE,FENCE_READY)).collation(BINARY)
                .limit(2).maxTime(QUERY_MS,TimeUnit.MILLISECONDS).into(new ArrayList<>());
        if (matches.size()!=1) throw unavailable();
        Document row = matches.getFirst();
        if (!(row.get(FENCE) instanceof Long count) || count < 0 || count == Long.MAX_VALUE)
            throw unavailable(); // explicit migration only, never auto-create a counter
        var result = db.getCollection(collection).updateOne(session,
                and(validatedTuple,eq("_id",row.get("_id")),eq(FENCE,count)),inc(FENCE,1L),
                new com.mongodb.client.model.UpdateOptions().collation(BINARY));
        if (result.getModifiedCount()!=1) throw unavailable();
    }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("MCP invocation fence unavailable");
    }
}
