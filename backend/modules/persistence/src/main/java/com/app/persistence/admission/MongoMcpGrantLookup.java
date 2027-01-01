package com.app.persistence.admission;

import com.app.persistence.admission.McpServicePrincipalVerifier.*;
import com.app.common.constant.CollectionNames;
import org.bson.types.ObjectId;
import com.mongodb.*;
import com.mongodb.client.*;
import org.bson.Document;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static com.mongodb.client.model.Filters.eq;

/** Dormant staged-schema adapter; no Spring bean, issuer or production database selection. */
final class MongoMcpGrantLookup implements GrantLookup {
    static final String TOKENS = "mcp_service_token_ledger";
    static final String CREDENTIALS = "mcp_service_authority_credentials";
    static final String ORGANIZATIONS = "mcp_service_authority_policies";
    static final String SUBJECTS = "mcp_service_authority_subjects";
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final TransactionOptions SNAPSHOT = TransactionOptions.builder()
            .readPreference(ReadPreference.primary()).readConcern(ReadConcern.SNAPSHOT)
            .writeConcern(WriteConcern.MAJORITY.withJournal(true)).maxCommitTime(2L, TimeUnit.SECONDS).build();
    private final MongoClient client;
    private final MongoDatabase database;

    MongoMcpGrantLookup(MongoClient client, MongoDatabase database) {
        this.client = Objects.requireNonNull(client);
        this.database = Objects.requireNonNull(database);
    }

    @Override public List<GrantSnapshot> findByDigest(String digest) {
        if (digest == null || !DIGEST.matcher(digest).matches()) return List.of();
        try (ClientSession session = client.startSession(ClientSessionOptions.builder().causallyConsistent(false).build())) {
            session.startTransaction(SNAPSHOT);
            try {
                List<GrantSnapshot> result = resolve(session, digest);
                session.commitTransaction(); // uncertain commit is denial, never cached/replayed authorization
                return result;
            } finally {
                if (session.hasActiveTransaction()) session.abortTransaction();
            }
        } catch (RuntimeException unavailableOrMalformed) {
            // Fixed exception deliberately discards raw database error and identifiers.
            throw new IllegalStateException("MCP authority lookup unavailable");
        }
    }

    // Caller must own an active verified transaction; this does not create or commit one.
    List<GrantSnapshot> findInTransaction(ClientSession session, String digest) {
        if (session == null || !session.hasActiveTransaction() || digest == null || !DIGEST.matcher(digest).matches())
            return List.of();
        return resolve(session, digest);
    }

    private List<GrantSnapshot> resolve(ClientSession session, String digest) {
        Document token = point(session, TOKENS, digest);
        if (token == null) return List.of();
        String credentialId = id(token, "credentialId");
        Document credential = point(session, CREDENTIALS, credentialId);
        if (credential == null) return List.of();
        String orgId = id(credential, "organizationId");
        String subjectId = id(credential, "subjectId");
        Document org = point(session, ORGANIZATIONS, orgId);
        Document subject = point(session, SUBJECTS, orgId + ":" + subjectId);
        if (org == null || subject == null) return List.of();
        // Require the actual mapped tenant, not only an independently staged policy row.
        if(ObjectId.isValid(orgId)&&!orgId.equals(new ObjectId(orgId).toHexString()))return List.of();
        Object actualId = ObjectId.isValid(orgId) ? new ObjectId(orgId) : orgId;
        var actual = database.getCollection(CollectionNames.ORGANIZATIONS).find(session,
                com.mongodb.client.model.Filters.or(eq("_id", actualId), eq("_id",orgId)))
                .projection(new Document("_id",1)).collation(com.mongodb.client.model.Collation.builder().locale("simple").build())
                .hintString("_id_").limit(2).maxTime(1500,TimeUnit.MILLISECONDS).into(new ArrayList<>());
        if(actual.size()!=1 || !actualId.equals(actual.getFirst().get("_id")))return List.of();

        long credentialRevision = revision(credential, "revision");
        long policyRevision = revision(org, "revision");
        long subjectRevision = revision(subject, "revision");
        if (!orgId.equals(id(token, "organizationId")) || !orgId.equals(id(subject, "organizationId"))
                || !subjectId.equals(id(subject, "subjectId"))
                || credentialRevision != revision(token, "credentialRevision")
                || policyRevision != revision(credential, "policyRevision")
                || subjectRevision != revision(credential, "subjectRevision")
                || !digest.equals(string(credential, "currentDigest"))) return List.of();

        Set<Scope> effective = scopes(credential);
        effective.retainAll(scopes(org));
        effective.retainAll(scopes(subject));
        return List.of(new GrantSnapshot(digest, credentialId, subjectId, orgId, orgId,
                credentialRevision, policyRevision, flag(credential, "enabled"), flag(token, "revoked"),
                flag(org, "enabled"), flag(subject, "enabled"), flag(org, "inboundEnabled"),
                date(token, "notBefore"), date(token, "expiresAt"), effective));
    }

    /** All keys are scalar _id values; Mongo's mandatory _id uniqueness includes revoked records.
     * Limit two defensively; exact binary key comparison rejects anomalous collation results.
     */
    private Document point(ClientSession session, String collection, String key) {
        List<Document> matches = database.getCollection(collection).find(session, eq("_id", key))
                .collation(com.mongodb.client.model.Collation.builder().locale("simple").build())
                .limit(2).maxTime(1500, TimeUnit.MILLISECONDS).into(new ArrayList<>());
        if (matches.isEmpty()) return null;
        if (matches.size() != 1 || !key.equals(string(matches.getFirst(), "_id"))
                || !Integer.valueOf(1).equals(matches.getFirst().get("schemaVersion")))
            throw new IllegalStateException("Invalid MCP authority data");
        return matches.getFirst();
    }

    private static String string(Document d, String field) {
        Object v = d.get(field);
        if (!(v instanceof String s)) throw new IllegalArgumentException("Invalid MCP authority data");
        return s;
    }
    private static String id(Document d, String field) {
        String s = string(d, field);
        if (!ID.matcher(s).matches()) throw new IllegalArgumentException("Invalid MCP authority data");
        return s;
    }
    private static long revision(Document d, String field) {
        Object v = d.get(field);
        if (!(v instanceof Long n) || n < 1) throw new IllegalArgumentException("Invalid MCP authority data");
        return n;
    }
    private static boolean flag(Document d, String field) {
        Object v = d.get(field);
        if (!(v instanceof Boolean b)) throw new IllegalArgumentException("Invalid MCP authority data");
        return b;
    }
    private static Instant date(Document d, String field) {
        Object v = d.get(field);
        if (!(v instanceof Date date)) throw new IllegalArgumentException("Invalid MCP authority data");
        return date.toInstant();
    }
    private static Set<Scope> scopes(Document d) {
        Object v = d.get("scopes");
        if (!(v instanceof List<?> values) || values.size() > Scope.values().length)
            throw new IllegalArgumentException("Invalid MCP authority data");
        Set<Scope> result = EnumSet.noneOf(Scope.class);
        for (Object value : values) {
            if (!(value instanceof String s) || !result.add(Scope.valueOf(s)))
                throw new IllegalArgumentException("Invalid MCP authority data");
        }
        return result;
    }
}
