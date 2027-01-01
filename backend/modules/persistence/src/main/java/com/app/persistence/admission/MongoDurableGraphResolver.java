package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.graph.DurableLinearGraphValidator;
import com.app.common.graph.DurableLinearGraphValidator.CompatiblePlan;
import com.app.common.graph.DurableLinearGraphValidator.Pin;
import com.app.common.model.task.WorkflowTask;
import com.app.common.model.task.parameters.DataTransformTaskParameters;
import com.app.common.model.trigger.TriggerConfig;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Collation;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.springframework.data.mongodb.core.convert.MongoConverter;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static com.app.persistence.admission.ManualRootAdmission.VERSION_INDEX;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Projections.include;

/**
 * Dormant read-only immutable graph compatibility resolver. Not an authentication provider,
 * admission/graph binding writer, live bean, run or terminal authority. Caller supplies a
 * trusted previously authorized pin and the verified admission primary snapshot session.
 */
final class MongoDurableGraphResolver {
    private static final Collation BINARY = Collation.builder().locale("simple").build();
    private static final Set<String> TASK_KEYS = Set.of("_class","taskId","type","parameters","isTool","nextTaskId");
    private static final Set<String> PARAMETER_KEYS = Set.of("_class","operation","inputData","expression");
    private static final Set<String> TRIGGER_KEYS = Set.of("_class","type","webhook","schedule","poll","mcp","form");
    private static final Set<String> POSITION_KEYS = Set.of("_class","x","y","displayName","studioDoneWire","studioChainOut");
    private final MongoClient client;
    private final MongoDatabase db;
    private final MongoConverter converter;
    private final long queryTimeoutMs;

    private MongoDurableGraphResolver(MongoClient client, MongoDatabase db, MongoConverter converter, long queryTimeoutMs) {
        this.client = client;
        this.db = db;
        this.converter = converter;
        this.queryTimeoutMs = queryTimeoutMs;
    }

    /** Same verified version index/readiness contract as real-source manual admission. No index creation. */
    static Optional<MongoDurableGraphResolver> openVerified(MongoClient client, String database,
                                                            MongoConverter converter, Duration queryTimeout) {
        Objects.requireNonNull(client);
        Objects.requireNonNull(converter);
        long timeout = Objects.requireNonNull(queryTimeout).toMillis();
        if (timeout < 1) throw new IllegalArgumentException("Positive query budget required");
        MongoDatabase db = client.getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY);
        try {
            return versionIndexReady(db, timeout)
                    ? Optional.of(new MongoDurableGraphResolver(client, db, converter, timeout)) : Optional.empty();
        } catch (RuntimeException invalidOrUnavailable) {
            return Optional.empty();
        }
    }

    /** Internal worker store must not accept a resolver from a different client/database. */
    boolean isBoundTo(MongoClient client, String database) {
        return this.client == client && db.getName().equals(database);
    }

    /**
     * Read only the immutable historical version, never a mutable definition/current pointer.
     * A pin is trusted internal context, not a credential. Use the same client's SNAPSHOT
     * transaction and keep DDL and published-version writers frozen/immutable. Mongo failures
     * propagate to the existing AdmissionTransactionRunner (sanitized by it).
     */
    Optional<CompatiblePlan> resolve(ClientSession session, Pin pin) {
        return resolveValidated(session, pin).map(ResolvedSnapshot::plan);
    }

    /** Fresh exclusively owned mapped snapshot for exact deterministic effect composition. */
    Optional<WorkflowVersion> resolveSnapshot(ClientSession session, Pin pin) {
        return resolveValidated(session,pin).map(ResolvedSnapshot::snapshot);
    }

    private record ResolvedSnapshot(WorkflowVersion snapshot, CompatiblePlan plan) {
        @Override public String toString() { return "ResolvedNativeSnapshot[redacted]"; }
    }

    private Optional<ResolvedSnapshot> resolveValidated(ClientSession session, Pin pin) {
        if (session == null || !session.hasActiveTransaction() || pin == null
                || !canonical(pin.organizationId()) || !canonical(pin.definitionId())) return Optional.empty();
        // Equality may also match array elements and alternate BSON numeric types.
        // Check exact scalar types and values on the returned row before mapping.
        var rows = db.getCollection(CollectionNames.WORKFLOW_VERSIONS).find(session,
                        and(eq("organizationId",pin.organizationId()),eq("workflowDefinitionId",pin.definitionId()),
                                eq("version",pin.version())))
                .projection(include("_id","_class","organizationId","workflowDefinitionId","version","snapshotType",
                        "tasks","trigger","layout","inputs","variables"))
                .collation(BINARY).hintString(VERSION_INDEX).limit(2)
                .maxTime(queryTimeoutMs, TimeUnit.MILLISECONDS).into(new ArrayList<Document>());
        if (rows.size() != 1) return Optional.empty();
        Document row = rows.getFirst();
        if (!rawShape(row,pin)) return Optional.empty();
        try {
            // Actual Spring mapping, but only after strict raw checks of the projected structures,
            // type discriminators and scalars. No arbitrary polymorphic type or coercion accepted.
            WorkflowVersion snapshot = converter.read(WorkflowVersion.class,row);
            return DurableLinearGraphValidator.validate(pin,snapshot)
                    .map(plan -> new ResolvedSnapshot(snapshot, plan));
        } catch (RuntimeException malformed) {
            return Optional.empty(); // no raw payload, discriminator, driver detail or stack trace
        }
    }

    private static boolean rawShape(Document row, Pin pin) {
        Object id = row.get("_id");
        if (!(id instanceof ObjectId || id instanceof String s && opaque(s) && !ObjectId.isValid(s))
                || !optionalClass(row,WorkflowVersion.class)
                || !pin.organizationId().equals(row.get("organizationId"))
                || !pin.definitionId().equals(row.get("workflowDefinitionId"))
                || !Integer.valueOf(pin.version()).equals(row.get("version"))
                || !"PUBLISHED".equals(row.get("snapshotType"))) return false;
        if (!(row.get("tasks") instanceof List<?> tasks) || tasks.isEmpty()
                || tasks.size() > DurableLinearGraphValidator.MAX_STEPS
                || !emptyArray(row.get("inputs")) || !emptyDocument(row.get("variables"))) return false;
        for (Object value : tasks) {
            if (!(value instanceof Document task) || !TASK_KEYS.containsAll(task.keySet()) || !optionalClass(task,WorkflowTask.class)
                    || !(task.get("taskId") instanceof String taskId) || !opaque(taskId)
                    || !"DATA_TRANSFORM".equals(task.get("type"))
                    || !optionalString(task.get("nextTaskId"))
                    || (task.get("isTool") != null && !Boolean.FALSE.equals(task.get("isTool")))
                    || !(task.get("parameters") instanceof Document params) || !PARAMETER_KEYS.containsAll(params.keySet())
                    || !DataTransformTaskParameters.class.getName().equals(params.get("_class"))
                    || !"CALCULATE_HASH".equals(params.get("operation")) || !"SHA-256".equals(params.get("expression"))
                    || !(params.get("inputData") instanceof String literal)
                    || literal.length() > DurableLinearGraphValidator.MAX_LITERAL_BYTES) return false;
        }
        if (row.get("trigger") != null) {
            if (!(row.get("trigger") instanceof Document trigger) || !TRIGGER_KEYS.containsAll(trigger.keySet())
                    || !optionalClass(trigger,TriggerConfig.class) || !"MANUAL".equals(trigger.get("type"))
                    || trigger.get("webhook") != null || trigger.get("schedule") != null || trigger.get("poll") != null
                    || trigger.get("mcp") != null || trigger.get("form") != null) return false;
        }
        if (row.get("layout") != null) {
            if (!(row.get("layout") instanceof Document layout) || layout.size() > tasks.size()) return false;
            for (Object value : layout.values()) {
                if (!(value instanceof Document position) || !POSITION_KEYS.containsAll(position.keySet())
                        || !optionalClass(position,WorkflowDefinition.NodePosition.class)
                        || !(position.get("x") instanceof Double x) || !Double.isFinite(x)
                        || !(position.get("y") instanceof Double y) || !Double.isFinite(y)
                        || !optionalString(position.get("displayName")) || !optionalString(position.get("studioDoneWire"))
                        || !optionalString(position.get("studioChainOut"))) return false;
            }
        }
        return true;
    }

    private static boolean versionIndexReady(MongoDatabase db, long timeout) {
        int count=0, matching=0;
        var keys=new Document("organizationId",1).append("workflowDefinitionId",1).append("version",1);
        try(var cursor=db.getCollection(CollectionNames.WORKFLOW_VERSIONS).listIndexes()
                .maxTime(timeout,TimeUnit.MILLISECONDS).iterator()) {
            while(cursor.hasNext()) {
                Document row=cursor.next();
                if(++count>64) return false;
                if(!VERSION_INDEX.equals(row.get("name"))) continue;
                if(!(row.get("key") instanceof Document actual)
                        || !new ArrayList<>(keys.entrySet()).equals(new ArrayList<>(actual.entrySet()))
                        || !Boolean.TRUE.equals(row.get("unique")) || Boolean.TRUE.equals(row.get("sparse"))
                        || Boolean.TRUE.equals(row.get("hidden")) || row.containsKey("partialFilterExpression")
                        || row.containsKey("expireAfterSeconds") || (row.containsKey("collation")
                        && (!(row.get("collation") instanceof Document collation) || !"simple".equals(collation.get("locale"))))) return false;
                matching++;
            }
        }
        return matching==1;
    }

    private static boolean optionalClass(Document doc, Class<?> expected) {
        return !doc.containsKey("_class") || expected.getName().equals(doc.get("_class"));
    }
    private static boolean optionalString(Object value) { return value == null || value instanceof String s && s.length() <= 128; }
    private static boolean emptyArray(Object value) { return value == null || value instanceof List<?> rows && rows.isEmpty(); }
    private static boolean emptyDocument(Object value) { return value == null || value instanceof Document doc && doc.isEmpty(); }
    private static boolean opaque(String value) { return value != null && value.matches("[A-Za-z0-9_-]{1,128}"); }
    private static boolean canonical(String value) { return opaque(value) && (!ObjectId.isValid(value) || value.equals(new ObjectId(value).toHexString())); }
}
