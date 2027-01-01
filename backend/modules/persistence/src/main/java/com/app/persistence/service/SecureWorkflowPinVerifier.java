package com.app.persistence.service;

import com.app.common.constant.CollectionNames;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.persistence.config.properties.WorkflowPersistenceProperties;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Collation;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Projections.include;
import static com.mongodb.client.model.Sorts.ascending;

/**
 * Read-only secure startup check. No workflow payload or graph is materialized:
 * the existing pin check needs identity, status, and snapshot type, not graph content.
 */
@Component
public final class SecureWorkflowPinVerifier {
    private static final Collation BINARY = Collation.builder().locale("simple").build();
    private static final String VERSION_INDEX = "org_workflow_version_unique";
    private static final int BATCH_SIZE = 128;
    private final MongoTemplate mongo;
    private final WorkflowPersistenceProperties properties;

    public SecureWorkflowPinVerifier(MongoTemplate mongo, WorkflowPersistenceProperties properties) {
        this.mongo = Objects.requireNonNull(mongo);
        this.properties = Objects.requireNonNull(properties);
    }

    public void verify() {
        var config = properties.getSecurePinScan();
        long maxDocuments = config.getMaxDocuments();
        Duration maxDuration = config.getMaxDuration();
        Duration queryTimeout = config.getQueryTimeout();
        if (maxDocuments < 1 || maxDocuments > 1_000_000
                || !validDuration(maxDuration, Duration.ofMinutes(30))
                || !validDuration(queryTimeout, Duration.ofSeconds(30))) {
            throw invalid("Invalid secure pin scan limits.");
        }
        long deadline = System.nanoTime() + maxDuration.toNanos();
        try {
            // A new database may not yet have a definitions collection; no writes
            // or implicit collection creation are needed for an empty scan.
            var database = mongo.getDb().withReadPreference(ReadPreference.primary());
            if (database.listCollectionNames().filter(eq("name", CollectionNames.WORKFLOW_DEFINITIONS))
                    .maxTime(Math.min(queryTimeout.toMillis(), remainingMillis(deadline)), TimeUnit.MILLISECONDS)
                    .first() == null) {
                remainingMillis(deadline);
                return;
            }
            var definitions = collection(CollectionNames.WORKFLOW_DEFINITIONS);
            var versions = collection(CollectionNames.WORKFLOW_VERSIONS);
            long seen = 0;
            // Single indexed cursor yields bounded server pages, not offset pages.
            // Mixed BSON string/ObjectId keys are covered by Mongo's total sort order.
            try (var cursor = definitions.find().projection(include("_id", "organizationId", "status", "publishedVersion"))
                    .sort(ascending("_id")).collation(BINARY).hintString("_id_").batchSize(BATCH_SIZE)
                    .limit((int) maxDocuments + 1)
                    .maxTime(remainingMillis(deadline), TimeUnit.MILLISECONDS).iterator()) {
                while (true) {
                    remainingMillis(deadline);
                    if (!cursor.hasNext()) break;
                    remainingMillis(deadline);
                    if (++seen > maxDocuments) {
                        throw invalid("Secure pin scan document ceiling reached; reconcile or explicitly raise the bounded limit.");
                    }
                    verifyRow(cursor.next(), versions, deadline, queryTimeout.toMillis());
                }
            }
            remainingMillis(deadline);
        } catch (VerificationFailure failure) {
            throw failure;
        } catch (RuntimeException unavailable) {
            // Driver diagnostics may expose identifiers or document values.
            // Fail startup without embedding those diagnostics in the exception.
            throw invalid("Secure workflow pin verification unavailable; verify database connectivity and required indexes.");
        }
    }

    private MongoCollection<Document> collection(String name) {
        return mongo.getCollection(name).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY);
    }

    private static void verifyRow(Document definition, MongoCollection<Document> versions,
                                  long deadline, long queryMillis) {
        String workflowId = mappedId(definition.get("_id"));
        if (workflowId == null) throw authorityIncomplete();
        // Preserve the existing exclusion for ephemeral node-test definitions.
        if (workflowId.startsWith("draft_")) return;
        Object status = definition.get("status");
        Object version = definition.get("publishedVersion");
        if (WorkflowStatus.DRAFT.name().equals(status) && version == null) return;
        if (!WorkflowStatus.PUBLISHED.name().equals(status) || !(version instanceof Integer pin) || pin < 1
                || !(definition.get("organizationId") instanceof String organizationId)
                || !opaqueCanonical(organizationId)) throw authorityIncomplete();

        // The required compound index is unique and the exact returned scalar
        // fields are checked independently, including BSON numeric type.
        long timeout = Math.min(queryMillis, remainingMillis(deadline));
        try (var matches = versions.find(and(eq("organizationId", organizationId),
                        eq("workflowDefinitionId", workflowId), eq("version", pin)))
                .projection(include("_id", "organizationId", "workflowDefinitionId", "version", "snapshotType"))
                .collation(BINARY).hintString(VERSION_INDEX).limit(2)
                .maxTime(timeout, TimeUnit.MILLISECONDS).iterator()) {
            if (!matches.hasNext()) throw missingPin();
            Document snapshot = matches.next();
            if (mappedId(snapshot.get("_id")) == null || !organizationId.equals(snapshot.get("organizationId"))
                    || !workflowId.equals(snapshot.get("workflowDefinitionId"))
                    || !pin.equals(snapshot.get("version"))
                    || !WorkflowVersionSnapshotType.PUBLISHED.name().equals(snapshot.get("snapshotType"))
                    || matches.hasNext()) throw missingPin();
        }
        remainingMillis(deadline);
    }

    private static String mappedId(Object value) {
        if (value instanceof ObjectId id) return id.toHexString();
        if (value instanceof String id && opaqueCanonical(id) && !ObjectId.isValid(id)) return id;
        return null; // Do not accept a raw string masquerading as a mapped BSON ObjectId.
    }

    private static boolean opaqueCanonical(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{1,128}")
                && (!ObjectId.isValid(id) || id.equals(new ObjectId(id).toHexString()));
    }

    private static boolean validDuration(Duration value, Duration ceiling) {
        return value != null && value.compareTo(Duration.ofMillis(1)) >= 0 && value.compareTo(ceiling) <= 0;
    }

    private static long remainingMillis(long deadline) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            throw invalid("Secure pin scan deadline reached; reconcile database health or explicitly raise the bounded limit.");
        }
        return Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining));
    }

    private static VerificationFailure authorityIncomplete() {
        return invalid("Workflow version authority is incomplete; reconcile before secure startup.");
    }

    private static VerificationFailure missingPin() {
        return invalid("Published snapshot authority is absent or invalid; restore authoritative history before secure startup.");
    }

    private static VerificationFailure invalid(String message) {
        return new VerificationFailure(message);
    }

    private static final class VerificationFailure extends IllegalStateException {
        VerificationFailure(String message) { super(message); }
    }
}
