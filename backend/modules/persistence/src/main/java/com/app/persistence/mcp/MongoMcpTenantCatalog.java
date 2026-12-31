package com.app.persistence.mcp;

import com.app.common.constant.CollectionNames;
import com.app.common.model.mcp.McpServicePrincipalVerifier.Principal;
import com.app.common.model.mcp.McpServicePrincipalVerifier.Scope;
import com.app.common.model.mcp.McpTenantDiscovery.*;
import com.app.common.model.mcp.McpTenantInvocation.ExactCatalogLookup;
import com.mongodb.*;
import com.mongodb.client.*;
import com.mongodb.client.model.Collation;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Projections.*;

/**
 * Dormant adapter: reads staged active registrations and authoritative existing definition/version
 * metadata in a primary snapshot. No bean, legacy fallback, migration writer or route wiring.
 */
public final class MongoMcpTenantCatalog implements CatalogLookup, ExactCatalogLookup {
    static final String ACTIVE = "mcp_tenant_active_catalog";
    static final String READY = "mcp_tenant_catalog_readiness";
    static final String NAME_INDEX = "mcp_tenant_active_name_unique";
    static final String WORKFLOW_INDEX = "mcp_tenant_active_workflow_unique";
    static final String VERSION_INDEX = "org_workflow_version_unique";
    private static final String ORG = "organizationId";
    private static final String WORKFLOW = "workflowDefinitionId";
    private static final String NAME = "toolName";
    private static final String PIN = "pinnedVersion";
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Pattern TOOL = Pattern.compile("[A-Za-z0-9_.-]{1,64}");
    private static final Collation BINARY = Collation.builder().locale("simple").build();
    private static final long QUERY_MS = 1500;
    private static final TransactionOptions SNAPSHOT = TransactionOptions.builder()
            .readPreference(ReadPreference.primary()).readConcern(ReadConcern.SNAPSHOT)
            .writeConcern(WriteConcern.MAJORITY.withJournal(true))
            .maxCommitTime(2L, TimeUnit.SECONDS).build();

    private final MongoClient client;
    private final MongoDatabase database;

    public MongoMcpTenantCatalog(MongoClient client, MongoDatabase database) {
        this.client = Objects.requireNonNull(client);
        this.database = Objects.requireNonNull(database).withReadPreference(ReadPreference.primary());
    }

    @Override public CatalogSnapshot findPage(Principal principal, String afterName, int limit) {
        if (!validPrincipal(principal,Scope.DISCOVER) || limit < 1 || limit > 101
                || (afterName != null && !TOOL.matcher(afterName).matches())) throw invalid();
        String org = principal.organizationId();
        Bson range = afterName == null ? eq(ORG, org) : and(eq(ORG, org), gt(NAME, afterName));
        return readSnapshot(org,range,afterName,limit);
    }

    /** QA-only discovery variant. Whole bounded page is denied if any tool is not a supported
     * explicit empty-input EXECUTION_ID snapshot; no partial pagination or false schema. */
    public CatalogSnapshot findEmptyInputPage(Principal principal, String afterName, int limit) {
        if (!validPrincipal(principal,Scope.DISCOVER) || limit < 1 || limit > 101
                || (afterName != null && !TOOL.matcher(afterName).matches())) throw invalid();
        String org = principal.organizationId();
        Bson range = afterName == null ? eq(ORG, org) : and(eq(ORG, org), gt(NAME, afterName));
        return readSnapshot(org,range,afterName,limit,true);
    }

    @Override public CatalogSnapshot findExact(Principal principal,String toolName) {
        if (!validPrincipal(principal,Scope.INVOKE) || toolName == null || !TOOL.matcher(toolName).matches())
            throw invalid();
        String org = principal.organizationId();
        // Exact tenant/name equality, no cursor, near matches, caller workflow/pin, or global fallback.
        // Request two rows so any unexpected ambiguity fails rather than silently returning the first.
        return readSnapshot(org,and(eq(ORG,org),eq(NAME,toolName)),null,2);
    }

    // For the proof-only invocation fence: reuse the exact existing bounded catalog checks
    // with the caller's snapshot. Index inspection remains outside the transaction itself.
    CatalogSnapshot findExactInTransaction(ClientSession session, Principal principal, String toolName) {
        if (session == null || !session.hasActiveTransaction() || !validPrincipal(principal,Scope.INVOKE)
                || toolName == null || !TOOL.matcher(toolName).matches()) throw invalid();
        String org = principal.organizationId();
        return resolve(session,org,and(eq(ORG,org),eq(NAME,toolName)),null,2);
    }

    CatalogSnapshot findEmptyInputPageInTransaction(ClientSession session,Principal principal,String afterName,int limit) {
        if (session==null || !session.hasActiveTransaction() || !validPrincipal(principal,Scope.DISCOVER)
                || limit<1 || limit>101 || (afterName!=null && !TOOL.matcher(afterName).matches())) throw invalid();
        String org=principal.organizationId();
        return resolve(session,org,afterName==null?eq(ORG,org):and(eq(ORG,org),gt(NAME,afterName)),afterName,limit,true);
    }

    boolean invocationIndexesReady() { return indexesReady(); }

    private static boolean validPrincipal(Principal principal,Scope scope) {
        return principal != null && principal.scopes().contains(scope)
                && ID.matcher(principal.organizationId()).matches();
    }

    private CatalogSnapshot readSnapshot(String org,Bson filter,String afterName,int limit) {
        return readSnapshot(org,filter,afterName,limit,false);
    }

    private CatalogSnapshot readSnapshot(String org,Bson filter,String afterName,int limit,boolean emptyContract) {
        try {
            // listIndexes is not supported in a transaction. Require verified indexes before and
            // after data reads; operational cutover must prohibit concurrent DDL while enabled.
            if (!indexesReady()) throw invalid();
            CatalogSnapshot result;
            try (ClientSession session = client.startSession(ClientSessionOptions.builder().causallyConsistent(false).build())) {
                session.startTransaction(SNAPSHOT);
                try {
                    result = resolve(session, org, filter, afterName, limit,emptyContract);
                    session.commitTransaction();
                } finally {
                    if (session.hasActiveTransaction()) session.abortTransaction();
                }
            }
            if (!indexesReady()) throw invalid();
            return result;
        } catch (RuntimeException unavailableOrInvalid) {
            // Fixed generic denial; never expose database diagnostics or catalog identifiers.
            throw invalid();
        }
    }

    private boolean indexesReady() {
        var active = indexes(ACTIVE);
        var versions = indexes(CollectionNames.WORKFLOW_VERSIONS);
        return exactUnique(active, NAME_INDEX, new Document(ORG, 1).append(NAME, 1))
                && exactUnique(active, WORKFLOW_INDEX, new Document(ORG, 1).append(WORKFLOW, 1))
                && exactUnique(versions, VERSION_INDEX, new Document(ORG, 1).append(WORKFLOW, 1).append("version", 1));
    }

    private List<Document> indexes(String collection) {
        // A bounded schema inventory: deny rather than scan an unbounded index list.
        List<Document> indexes = new ArrayList<>();
        try (MongoCursor<Document> cursor = database.getCollection(collection).listIndexes()
                .maxTime(QUERY_MS, TimeUnit.MILLISECONDS).iterator()) {
            while (cursor.hasNext()) {
                if (indexes.size() >= 64) throw invalid();
                indexes.add(cursor.next());
            }
        }
        return indexes;
    }

    private static boolean exactUnique(List<Document> indexes, String name, Document keys) {
        return indexes.stream().filter(i -> name.equals(i.get("name"))).filter(i -> {
            Object key = i.get("key");
            return key instanceof Document actual
                    && new ArrayList<>(keys.entrySet()).equals(new ArrayList<>(actual.entrySet()))
                    && Boolean.TRUE.equals(i.get("unique"))
                    && !i.containsKey("partialFilterExpression") && !i.containsKey("expireAfterSeconds")
                    && !Boolean.TRUE.equals(i.get("sparse")) && !Boolean.TRUE.equals(i.get("hidden"))
                    && (!i.containsKey("collation") || (i.get("collation") instanceof Document c
                    && "simple".equals(c.get("locale"))));
        }).count() == 1;
    }

    private CatalogSnapshot resolve(ClientSession session,String org,Bson filter,String afterName,int limit) {
        return resolve(session,org,filter,afterName,limit,false);
    }
    private CatalogSnapshot resolve(ClientSession session, String org, Bson filter, String afterName, int limit,boolean emptyContract) {
        // A missing marker is not an empty authorized catalog. Only a future verified migration
        // transaction may write readiness, after checking exact canonical publication provenance.
        var markers = database.getCollection(READY).find(session, eq("_id", org))
                .projection(include("_id", "schemaVersion", "ready"))
                .collation(BINARY).hintString("_id_").limit(2)
                .maxTime(QUERY_MS, TimeUnit.MILLISECONDS).into(new ArrayList<>());
        if (markers.size() != 1 || !org.equals(string(markers.getFirst(), "_id"))
                || !Integer.valueOf(1).equals(markers.getFirst().get("schemaVersion"))
                || !flag(markers.getFirst(), "ready")) throw invalid();

        List<Document> registrations = database.getCollection(ACTIVE).find(session, filter)
                .projection(include("schemaVersion", ORG, WORKFLOW, NAME, PIN, "active"))
                .collation(BINARY).hintString(NAME_INDEX).sort(new Document(NAME, 1)).limit(limit)
                .maxTime(QUERY_MS, TimeUnit.MILLISECONDS).into(new ArrayList<>());
        if (registrations.isEmpty()) return new CatalogSnapshot(true, List.of());

        // Collect a bounded set of exact string workflow IDs and positive Int32 pins. Current
        // writers use UUID strings; legacy ObjectId documents require explicit migration review.
        Map<String, Registration> byWorkflow = new LinkedHashMap<>();
        String previous = afterName;
        for (Document d : registrations) {
            String workflow = id(d, WORKFLOW);
            String name = string(d, NAME);
            if (!Integer.valueOf(1).equals(d.get("schemaVersion")) || !org.equals(id(d, ORG))
                    || !flag(d, "active") || !TOOL.matcher(name).matches()
                    || (previous != null && previous.compareTo(name) >= 0)
                    || byWorkflow.putIfAbsent(workflow, new Registration(name, version(d, PIN))) != null)
                throw invalid();
            previous = name;
        }

        // Two batched, indexed metadata reads rather than N+1 queries or global tenant scans.
        List<Document> definitions = database.getCollection(CollectionNames.WORKFLOW_DEFINITIONS)
                .find(session, and(eq(ORG, org), in("_id", byWorkflow.keySet())))
                .projection(include("_id", ORG, "status", "publishedVersion"))
                .collation(BINARY).hintString("_id_").limit(byWorkflow.size() + 1)
                .maxTime(QUERY_MS, TimeUnit.MILLISECONDS).into(new ArrayList<>());
        Map<String, Document> definitionsById = new HashMap<>();
        for (Document d : definitions) {
            String workflow = id(d, "_id");
            Registration registration = byWorkflow.get(workflow);
            if (registration == null || !org.equals(id(d, ORG))
                    || !"PUBLISHED".equals(string(d, "status"))
                    || registration.pin() != version(d, "publishedVersion")
                    || definitionsById.putIfAbsent(workflow, d) != null) throw invalid();
        }
        if (definitionsById.size() != byWorkflow.size()) throw invalid();

        List<Bson> points = byWorkflow.entrySet().stream()
                .map(e -> and(eq(WORKFLOW, e.getKey()), eq("version", e.getValue().pin()))).toList();
        Bson versionFilter=and(eq(ORG, org), or(points));
        if (emptyContract) versionFilter=and(versionFilter,size("inputs",0),
                eq("trigger.mcp.responseMode","EXECUTION_ID"),exists("trigger.mcp.inputSchema",false));
        List<Document> versions = database.getCollection(CollectionNames.WORKFLOW_VERSIONS)
                .find(session, versionFilter)
                .projection(fields(excludeId(), include(ORG, WORKFLOW, "version", "snapshotType",
                        "trigger.type", "trigger.mcp.active", "trigger.mcp.toolName",
                        "trigger.mcp.responseMode","trigger.mcp.responseTaskId")))
                .collation(BINARY).hintString(VERSION_INDEX).limit(byWorkflow.size() + 1)
                .maxTime(QUERY_MS, TimeUnit.MILLISECONDS).into(new ArrayList<>());
        Map<String, Document> versionsById = new HashMap<>();
        for (Document d : versions) {
            String workflow = id(d, WORKFLOW);
            Registration registration = byWorkflow.get(workflow);
            Document trigger = child(d, "trigger");
            Document mcp = child(trigger, "mcp");
            if (registration == null || !org.equals(id(d, ORG))
                    || registration.pin() != version(d, "version")
                    || !"PUBLISHED".equals(string(d, "snapshotType"))
                    || !"MCP".equals(string(trigger, "type"))
                    || !flag(mcp, "active") || !registration.name().equals(string(mcp, "toolName"))
                    || (emptyContract && (!"EXECUTION_ID".equals(mcp.get("responseMode")) || mcp.get("responseTaskId")!=null))
                    || versionsById.putIfAbsent(workflow, d) != null) throw invalid();
        }
        if (versionsById.size() != byWorkflow.size()) throw invalid();

        List<CatalogRow> rows = new ArrayList<>();
        byWorkflow.forEach((workflow, registration) -> rows.add(new CatalogRow(
                org, workflow, true, registration.name(), registration.pin(),
                org, workflow, true, registration.pin(), org, workflow, registration.pin(),
                true, true, registration.name())));
        return new CatalogSnapshot(true, rows);
    }

    private record Registration(String name, int pin) {}

    private static String string(Document d, String key) {
        if (!(d.get(key) instanceof String value)) throw invalid();
        return value;
    }
    private static String id(Document d, String key) {
        String value = string(d, key);
        if (!ID.matcher(value).matches()) throw invalid();
        return value;
    }
    private static int version(Document d, String key) {
        if (!(d.get(key) instanceof Integer value) || value < 1) throw invalid();
        return value;
    }
    private static boolean flag(Document d, String key) {
        if (!(d.get(key) instanceof Boolean value)) throw invalid();
        return value;
    }
    private static Document child(Document d, String key) {
        if (!(d.get(key) instanceof Document value)) throw invalid();
        return value;
    }
    private static IllegalStateException invalid() {
        return new IllegalStateException("MCP tenant catalog unavailable");
    }
}
