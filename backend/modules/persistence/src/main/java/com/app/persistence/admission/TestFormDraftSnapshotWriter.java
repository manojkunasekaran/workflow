package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.app.common.model.form.FormSlugUtils;
import com.app.common.model.trigger.FormEnvironment;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Collation;
import org.bson.Document;
import org.bson.types.ObjectId;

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
 * Staged insert-only capture of an actual saved TEST form graph.
 *
 * No bean, route, automatic schema provisioning or READY transition. Candidate
 * registration metadata does not establish source authority. Only after ALL
 * source writers use the shared protocol may a coordinated issuance transaction
 * call this writer alongside link/pin creation and canonical audit. The caller
 * must supply a server-generated, stable snapshot ID before transaction retries.
 * An uncertain commit requires reconciliation, not blind retry.
 *
 * TEST graphs live in a separate collection and never consume published or
 * backup version numbers. Snapshot documents are never updated or overwritten.
 */
final class TestFormDraftSnapshotWriter {
    static final String COLLECTION = CollectionNames.TEST_FORM_DRAFT_SNAPSHOTS;
    static final String SCHEMA_ID = "test-form-draft-snapshot-schema-v1";
    private static final Collation BINARY = Collation.builder().locale("simple").build();
    private static final List<String> GRAPH_FIELDS = List.of("name", "tasks", "trigger", "layout",
            "variables", "inputs", "integrationId", "useCaseTitle", "useCaseDescription");
    private final MongoDatabase db;
    private final SourceAuthorityPreparation authority;
    private final ScopedSourceWriteFence fence;

    TestFormDraftSnapshotWriter(MongoClient client, String database) {
        db = Objects.requireNonNull(client).getDatabase(database)
                .withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY)
                .withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        authority = new SourceAuthorityPreparation(client, database);
        fence = new ScopedSourceWriteFence(client, database);
    }

    record Captured(String snapshotId, String organizationId, String workflowDefinitionId,
                    String registrationId, int sourceDraftVersion, Instant registrationUpdatedAt) {
        @Override public String toString() { return "CapturedTestDraft[redacted]"; }
    }

    /**
     * Package-private transaction callback only. No raw graph supplied by
     * callers; the exact stored registration and draft are loaded using the
     * same client/session. Failure aborts the caller's transaction.
     */
    Captured capture(ClientSession session, SourceAuthorityPreparation.BoundContext context,
                     String workflowId, String registrationId, String snapshotId, Instant now) {
        try {
            if (!canonical(workflowId) || !canonicalUuid(registrationId)
                    || !canonicalUuid(snapshotId) || context == null || now == null
                    || !authority.hasCurrentOrganizationAdmin(session, context, now))
                throw new ScopedSourceWriteFence.NotReady();

            // Explicit operator-provisioned schema, never auto-create on an API call.
            if (!new Document("_id", SCHEMA_ID).append("protocol", 1).append("state", "SNAPSHOT_SCHEMA")
                    .equals(db.getCollection(COLLECTION).find(session, eq("_id", SCHEMA_ID))
                            .collation(BINARY).hintString("_id_").maxTime(5, TimeUnit.SECONDS).first()))
                throw new ScopedSourceWriteFence.NotReady();

            var registration = db.getCollection(CollectionNames.FORM_REGISTRATIONS)
                    .find(session, eq("_id", registrationId))
                    .projection(include("_id", "organizationId", "workflowDefinitionId", "environment",
                            "slug", "active", "sourceDraftVersion", "updatedAt"))
                    .collation(BINARY).hintString("_id_").maxTime(5, TimeUnit.SECONDS).first();

            // Spring Data may map 24-character hexadecimal String IDs to ObjectId.
            Object expectedId = ObjectId.isValid(workflowId) ? new ObjectId(workflowId) : workflowId;
            var drafts = db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS)
                    .find(session, or(eq("_id", expectedId), eq("_id", workflowId)))
                    .projection(include("_id", "organizationId", "status", "draftVersion",
                            "name", "tasks", "trigger", "layout", "variables", "inputs",
                            "integrationId", "useCaseTitle", "useCaseDescription"))
                    .collation(BINARY).hintString("_id_").limit(2)
                    .maxTime(5, TimeUnit.SECONDS).into(new ArrayList<>());
            if (drafts.size() != 1 || !expectedId.equals(drafts.getFirst().get("_id")))
                throw new ScopedSourceWriteFence.NotReady();

            Document snapshot = project(context, workflowId, registrationId, snapshotId,
                    registration, drafts.getFirst(), now);

            // All source checks occur before the shared admission fence. No READY
            // guard means no insert. Coordinated writers must serialize the actor
            // and organization mutations using exactly these scopes.
            fence.fenceAdmission(session, context.actor(), context.organization());
            db.getCollection(COLLECTION).insertOne(session, snapshot);

            return new Captured(snapshotId, context.organization(), workflowId, registrationId,
                    snapshot.getInteger("sourceDraftVersion"), snapshot.getDate("registrationUpdatedAt").toInstant());
        } catch (RuntimeException failure) {
            try { if (session != null && session.hasActiveTransaction()) session.abortTransaction(); }
            catch (RuntimeException ignored) { /* failed session is discarded by caller */ }
            throw failure;
        }
    }

    /** Internal projection of freshly read BSON; no session signing secret or arbitrary source metadata. */
    static Document project(SourceAuthorityPreparation.BoundContext context, String workflowId,
                            String registrationId, String snapshotId, Document registration,
                            Document draft, Instant now) {
        String org = context.organization();
        Object expectedId = ObjectId.isValid(workflowId) ? new ObjectId(workflowId) : workflowId;
        if (registration == null || draft == null || !registrationId.equals(registration.get("_id"))
                || !expectedId.equals(draft.get("_id")) || !org.equals(registration.get("organizationId"))
                || !org.equals(draft.get("organizationId")) || !workflowId.equals(registration.get("workflowDefinitionId"))
                || !"TEST".equals(registration.get("environment")) || !Boolean.TRUE.equals(registration.get("active"))
                || !(registration.get("sourceDraftVersion") instanceof Integer revision) || revision < 1
                || !revision.equals(draft.get("draftVersion"))
                || !(registration.get("updatedAt") instanceof Date updatedAt) || updatedAt.toInstant().isAfter(now)
                || !("DRAFT".equals(draft.get("status")) || "PUBLISHED".equals(draft.get("status")))
                || !(registration.get("slug") instanceof String slug) || slug.isBlank()
                || !(draft.get("trigger") instanceof Document trigger) || !"FORM".equals(trigger.get("type"))
                || !(trigger.get("form") instanceof Document form) || !Boolean.TRUE.equals(form.get("active"))
                || !(form.get("slug") instanceof String formSlug) || formSlug.isBlank()
                || !slug.equals(FormSlugUtils.registrationSlug(formSlug, FormEnvironment.TEST)))
            throw new ScopedSourceWriteFence.NotReady();

        Document snapshot = new Document("_id", snapshotId).append("organizationId", org)
                .append("workflowDefinitionId", workflowId).append("registrationId", registrationId)
                .append("sourceDraftVersion", revision).append("registrationUpdatedAt", updatedAt)
                .append("snapshotType", "TEST_DRAFT").append("protocol", 1).append("slug", slug)
                .append("createdAt", Date.from(now)).append("createdBy", context.actor().toHexString());
        // Explicit graph field list matches existing version mapper payload.
        for (String field : GRAPH_FIELDS) if (draft.containsKey(field)) snapshot.append(field, draft.get(field));
        return snapshot;
    }

    private static boolean canonical(String value) {
        return value != null && value.matches("[A-Za-z0-9_-]{1,128}")
                && (!ObjectId.isValid(value) || value.equals(new ObjectId(value).toHexString()));
    }

    private static boolean canonicalUuid(String value) {
        if (value == null || value.length() != 36) return false;
        try { return UUID.fromString(value).toString().equals(value); }
        catch (IllegalArgumentException invalid) { return false; }
    }
}
