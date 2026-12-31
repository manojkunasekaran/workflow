package com.app.persistence.mcp;

import com.app.common.model.mcp.McpServicePrincipalVerifier;
import com.app.common.model.mcp.McpServicePrincipalVerifier.Scope;
import com.mongodb.*;
import com.mongodb.client.*;
import com.mongodb.client.model.Collation;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static com.app.persistence.mcp.MongoMcpGrantLookup.*;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.*;

/**
 * Dormant staged issuer/revoker. No Spring bean, HTTP/API, app membership mapping or token
 * retrieval. The caller MUST construct Admin only from a verified trusted request context.
 */
public final class MongoMcpCredentialStore {
    static final String ADMINS = "mcp_service_admin_authority";
    static final String JOURNAL = "canonical_audit_events";
    static final String DELIVERY = "audit_delivery_outbox";
    static final String FENCE = "managementFence";
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");
    private static final Duration HARD_MAX_LIFETIME = Duration.ofDays(90);
    private static final Collation BINARY = Collation.builder().locale("simple").build();
    private static final TransactionOptions SNAPSHOT = TransactionOptions.builder()
            .readPreference(ReadPreference.primary()).readConcern(ReadConcern.SNAPSHOT)
            .writeConcern(WriteConcern.MAJORITY.withJournal(true))
            .maxCommitTime(2L, TimeUnit.SECONDS).build();

    public record Admin(String organizationId, String actorRef, long revision) {
        @Override public String toString() { return "McpCredentialAdmin[redacted]"; }
    }
    public record Issue(Admin admin, String operationId, String credentialId, String subjectId,
                        Set<Scope> scopes, Duration lifetime) {
        public Issue { scopes = scopes == null ? Set.of() : Set.copyOf(scopes); }
        @Override public String toString() { return "McpCredentialIssue[redacted]"; }
    }
    public record Revoke(Admin admin, String operationId, String credentialId, long expectedRevision) {
        @Override public String toString() { return "McpCredentialRevoke[redacted]"; }
    }
    public enum Decision { ISSUED, REVOKED, DENIED, UNCERTAIN }
    /** Token is one-time response-only. Never persist or log this object or its token. */
    public record Result(Decision decision, String token) {
        @Override public String toString() { return "McpCredentialResult[" + decision + "]"; }
    }

    private final MongoClient client;
    private final MongoDatabase database;
    private final Clock clock;
    private final Duration maxLifetime;
    private final SecureRandom random;

    public MongoMcpCredentialStore(MongoClient client, MongoDatabase database, Clock clock, Duration maxLifetime) {
        this(client,database,clock,maxLifetime,new SecureRandom());
    }

    /** Package-private randomness seam solely for isolated deterministic collision tests. */
    MongoMcpCredentialStore(MongoClient client, MongoDatabase database, Clock clock,
                            Duration maxLifetime, SecureRandom random) {
        this.client = Objects.requireNonNull(client);
        this.database = Objects.requireNonNull(database).withReadPreference(ReadPreference.primary());
        this.clock = Objects.requireNonNull(clock);
        this.maxLifetime = Objects.requireNonNull(maxLifetime);
        this.random = Objects.requireNonNull(random);
        if (maxLifetime.compareTo(Duration.ofMinutes(1)) < 0 || maxLifetime.compareTo(HARD_MAX_LIFETIME) > 0)
            throw invalid();
    }

    public Result issue(Issue command) {
        if (command == null || !valid(command.admin(),command.operationId(),command.credentialId())
                || !validId(command.subjectId()) || command.scopes().isEmpty()
                || command.lifetime() == null || command.lifetime().compareTo(Duration.ofMinutes(1)) < 0
                || command.lifetime().compareTo(maxLifetime) > 0) return denied();
        try {
            // Generate 256 uniformly random bits, reuse the verifier's canonical digest contract.
            byte[] bytes = new byte[32];
            String token;
            try {
                random.nextBytes(bytes);
                token = "wap_mcp_v1_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            } finally { Arrays.fill(bytes,(byte)0); }
            String digest = McpServicePrincipalVerifier.digestForLookup(token).orElseThrow();
            return transaction(session -> {
                issueInTransaction(session,command,digest);
                return new Result(Decision.ISSUED,token);
            });
        } catch (RuntimeException invalidOrUnavailable) { return denied(); }
    }

    public Result revoke(Revoke command) {
        if (command == null || !valid(command.admin(),command.operationId(),command.credentialId())
                || command.expectedRevision() < 1 || command.expectedRevision() == Long.MAX_VALUE) return denied();
        return transaction(session -> {
            revokeInTransaction(session,command);
            return new Result(Decision.REVOKED,null);
        });
    }

    @FunctionalInterface private interface Mutation { Result run(ClientSession session); }

    /**
     * Mutation callback runs at most once per call. If the commit call fails, never deliver the
     * plaintext or automatically rerun the body. Unknown outcome needs durable reconciliation.
     */
    private Result transaction(Mutation mutation) {
        boolean commitStarted = false;
        try (ClientSession session = client.startSession(ClientSessionOptions.builder().causallyConsistent(false).build())) {
            session.startTransaction(SNAPSHOT);
            try {
                Result result = mutation.run(session);
                commitStarted = true;
                session.commitTransaction();
                return result;
            } finally {
                if (!commitStarted && session.hasActiveTransaction()) session.abortTransaction();
            }
        } catch (RuntimeException unavailableOrInvalid) {
            return new Result(commitStarted ? Decision.UNCERTAIN : Decision.DENIED,null);
        }
    }

    private void issueInTransaction(ClientSession session, Issue command, String digest) {
        Admin admin = command.admin();
        String org = admin.organizationId();
        authorizeAdmin(session,admin);
        Document policy = policy(session,org);
        if (!flag(policy,"enabled") || !flag(policy,"inboundEnabled")) throw invalid();
        Document subject = point(session,SUBJECTS,org + ":" + command.subjectId(),eq("organizationId",org));
        if (!org.equals(id(subject,"organizationId")) || !command.subjectId().equals(id(subject,"subjectId"))
                || !flag(subject,"enabled")) throw invalid();
        Set<Scope> effective = scopes(policy);
        effective.retainAll(scopes(subject));
        if (!effective.containsAll(command.scopes())) throw invalid();
        long policyRevision = positive(policy,"revision");
        long subjectRevision = positive(subject,"revision");
        // CAS writes serialize this decision with all authorized policy/subject mutations.
        touch(session,ORGANIZATIONS,policy,eq("_id",org));
        touch(session,SUBJECTS,subject,eq("organizationId",org));

        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        Instant expiresAt = now.plus(command.lifetime());
        // Never overwrite an existing credential, or reissue/reuse a previously revoked digest.
        collection(CREDENTIALS).insertOne(session,new Document("_id",command.credentialId()).append("schemaVersion",1)
                .append("organizationId",org).append("subjectId",command.subjectId())
                .append("revision",1L).append("policyRevision",policyRevision).append("subjectRevision",subjectRevision)
                .append("currentDigest",digest).append("enabled",true)
                .append("scopes",command.scopes().stream().map(Enum::name).sorted().toList()));
        collection(TOKENS).insertOne(session,new Document("_id",digest).append("schemaVersion",1)
                .append("credentialId",command.credentialId()).append("organizationId",org)
                .append("credentialRevision",1L).append("revoked",false)
                .append("notBefore",Date.from(now)).append("expiresAt",Date.from(expiresAt)));
        audit(session,admin,command.operationId(),command.credentialId(),"MCP_CREDENTIAL_ISSUED",1L,policyRevision,now);
    }

    private void revokeInTransaction(ClientSession session, Revoke command) {
        Admin admin = command.admin();
        String org = admin.organizationId();
        authorizeAdmin(session,admin);
        Document policy = policy(session,org);
        long policyRevision = positive(policy,"revision");
        // Even if the target subject/policy has already been disabled, an authorized current
        // tenant admin can reduce authority. Do not re-enable or rotate in this transaction.
        touch(session,ORGANIZATIONS,policy,eq("_id",org));
        Document credential = point(session,CREDENTIALS,command.credentialId(),eq("organizationId",org));
        long oldRevision = positive(credential,"revision");
        if (!org.equals(id(credential,"organizationId")) || oldRevision != command.expectedRevision()
                || !flag(credential,"enabled")) throw invalid();
        String digest = string(credential,"currentDigest");
        if (!DIGEST.matcher(digest).matches()) throw invalid();
        Document ledger = point(session,TOKENS,digest,eq("organizationId",org));
        if (!org.equals(id(ledger,"organizationId")) || !command.credentialId().equals(id(ledger,"credentialId"))
                || oldRevision != positive(ledger,"credentialRevision") || flag(ledger,"revoked")) throw invalid();
        requireOne(collection(CREDENTIALS).updateOne(session,and(eq("_id",command.credentialId()),eq("organizationId",org),
                eq("revision",oldRevision),eq("currentDigest",digest),eq("enabled",true)),
                combine(set("enabled",false),inc("revision",1L))).getModifiedCount());
        requireOne(collection(TOKENS).updateOne(session,and(eq("_id",digest),eq("organizationId",org),
                eq("credentialId",command.credentialId()),eq("credentialRevision",oldRevision),eq("revoked",false)),
                set("revoked",true)).getModifiedCount());
        audit(session,admin,command.operationId(),command.credentialId(),"MCP_CREDENTIAL_REVOKED",
                oldRevision+1,policyRevision,clock.instant().truncatedTo(ChronoUnit.MILLIS));
    }

    private void authorizeAdmin(ClientSession session, Admin admin) {
        String org = admin.organizationId();
        Document grant = point(session,ADMINS,org + ":" + admin.actorRef(),eq("organizationId",org));
        if (!org.equals(id(grant,"organizationId")) || !admin.actorRef().equals(id(grant,"actorRef"))
                || positive(grant,"revision") != admin.revision()
                || !flag(grant,"enabled") || !flag(grant,"canManageMcpCredentials")) throw invalid();
        touch(session,ADMINS,grant,eq("organizationId",org));
    }

    private Document policy(ClientSession session,String org) {
        return point(session,ORGANIZATIONS,org,eq("_id",org));
    }

    private Document point(ClientSession session,String name,String key,Bson tenant) {
        List<Document> docs = collection(name).find(session,and(eq("_id",key),tenant))
                .collation(BINARY).hintString("_id_").limit(2).maxTime(1500,TimeUnit.MILLISECONDS)
                .into(new ArrayList<>());
        if (docs.size() != 1 || !key.equals(string(docs.getFirst(),"_id"))
                || !Integer.valueOf(1).equals(docs.getFirst().get("schemaVersion"))) throw invalid();
        return docs.getFirst();
    }

    private void touch(ClientSession session,String name,Document doc,Bson tenant) {
        long rev = positive(doc,"revision");
        Object value = doc.get(FENCE);
        if (!(value instanceof Long previous) || previous < 0 || previous == Long.MAX_VALUE) throw invalid();
        requireOne(collection(name).updateOne(session,and(eq("_id",string(doc,"_id")),tenant,
                eq("revision",rev),eq(FENCE,previous)),inc(FENCE,1L)).getModifiedCount());
    }

    private void audit(ClientSession session,Admin admin,String operation,String credential,String action,
                       long credentialRevision,long policyRevision,Instant now) {
        String org = admin.organizationId();
        String event = operationKey(org,operation);
        Date time = Date.from(now);
        // Match canonical journal/delivery schema and separate immutable content from mutable delivery.
        collection(JOURNAL).insertOne(session,new Document("_id",event).append("eventId",event).append("schemaVersion",1)
                .append("partitionType","VERIFIED_ORG").append("partitionScopeId",org).append("organizationId",org)
                .append("operationEventKey",event).append("operationId",operation).append("correlationId",operation)
                .append("domain","CREDENTIAL").append("action",action).append("source","ADMIN")
                .append("producer","mcp_credential_store").append("actorKind","USER").append("actorRef",admin.actorRef())
                .append("resourceType","MCP_SERVICE_CREDENTIAL").append("resourceId",credential)
                .append("credentialRevision",credentialRevision).append("policyVersion",policyRevision)
                .append("outcome","ACCEPTED").append("occurredAt",time).append("recordedAt",time));
        collection(DELIVERY).insertOne(session,new Document("_id",event).append("schemaVersion",1)
                .append("partitionType","VERIFIED_ORG").append("partitionScopeId",org)
                .append("eventId",event).append("sinkId","CANONICAL_PROJECTION")
                .append("status","PENDING").append("dueAt",time).append("attempts",0L).append("publisherFence",0L));
    }

    // Deterministic operation identity only; never contains token/digest or user payload.
    static String operationKey(String org,String operation) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
                    ("wap:mcp:credential-operation:v1\0" + org + "\0" + operation).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) { throw invalid(); }
    }

    private MongoCollection<Document> collection(String name) { return database.getCollection(name); }
    private static Result denied() { return new Result(Decision.DENIED,null); }
    private static IllegalStateException invalid() { return new IllegalStateException("MCP credential operation unavailable"); }
    private static void requireOne(long count) { if (count != 1) throw invalid(); }
    private static boolean valid(Admin admin,String operation,String credential) {
        return admin != null && validId(admin.organizationId()) && validId(admin.actorRef()) && admin.revision() > 0
                && validId(operation) && validId(credential);
    }
    private static boolean validId(String s) { return s != null && ID.matcher(s).matches(); }
    private static String string(Document doc,String key) {
        if (!(doc.get(key) instanceof String s)) throw invalid();
        return s;
    }
    private static String id(Document doc,String key) {
        String s = string(doc,key); if (!validId(s)) throw invalid(); return s;
    }
    private static long positive(Document doc,String key) {
        if (!(doc.get(key) instanceof Long n) || n < 1) throw invalid();
        return n;
    }
    private static boolean flag(Document doc,String key) {
        if (!(doc.get(key) instanceof Boolean b)) throw invalid();
        return b;
    }
    private static Set<Scope> scopes(Document doc) {
        if (!(doc.get("scopes") instanceof List<?> values) || values.size() > Scope.values().length) throw invalid();
        Set<Scope> result = EnumSet.noneOf(Scope.class);
        for (Object v : values) if (!(v instanceof String s) || !result.add(Scope.valueOf(s))) throw invalid();
        return result;
    }
}
