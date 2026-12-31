package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.bson.types.ObjectId;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Projections.include;
import static com.mongodb.client.model.Updates.*;

/**
 * QA-only bounded draft-name edit and workflow-scoped monotonic edit epoch.
 * No full authoring validator, form sync, API, bean, production actor authentication,
 * migration, or publication/write activation. All real source writers must coordinate
 * before any live use. A stale/replayed edit is never retried as a new edit.
 */
final class DraftMetadataEditStore {
    static final String EPOCHS = "qa_draft_edit_epochs";
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final AdmissionHmac identity;
    private final ScopedSourceWriteFence sourceFence;
    private final MongoManualAdmissionAuthorization authority;
    private final MongoManualAdmissionAuthorization.VerifiedActor actor;
    private final long timeoutMs;

    private DraftMetadataEditStore(MongoClient client, String database, Clock clock,
            AdmissionTransactionRunner.Limits limits, byte[] key,
            MongoManualAdmissionAuthorization.VerifiedActor actor, MongoManualAdmissionAuthorization authority, long timeoutMs) {
        db = client.getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        runner = new AdmissionTransactionRunner(client, clock, limits);
        identity = new AdmissionHmac(key);
        sourceFence = new ScopedSourceWriteFence(client, database);
        this.actor = actor;
        this.authority = authority;
        this.timeoutMs = timeoutMs;
    }

    static Optional<DraftMetadataEditStore> openVerified(MongoClient client, String database, Clock clock,
            AdmissionTransactionRunner.Limits limits, byte[] key,
            MongoManualAdmissionAuthorization.VerifiedActor actor, Duration timeout) {
        // Explicit QA fixture database restriction prevents accidental construction on real source.
        if (database == null || !database.matches("wap_qa_draft_metadata_[a-f0-9]{32}")) return Optional.empty();
        return MongoManualAdmissionAuthorization.openVerified(client, database, actor, timeout)
                .map(auth -> new DraftMetadataEditStore(client, database, clock, limits, key, actor, auth, timeout.toMillis()));
    }

    record Command(String organizationId, String actorRef, String workflowId, int expectedDraftVersion,
                   long expectedEditEpoch, String nextName) {
        Command {
            if (!opaque(organizationId) || !opaque(actorRef) || !opaque(workflowId)
                    || expectedDraftVersion < 1 || expectedDraftVersion == Integer.MAX_VALUE
                    || expectedEditEpoch < 1 || expectedEditEpoch == Long.MAX_VALUE
                    || nextName == null || !nextName.matches("[A-Za-z0-9][A-Za-z0-9 ._-]{0,79}")
                    || !nextName.equals(nextName.strip())) throw new IllegalArgumentException("Invalid bounded draft edit");
        }
        @Override public String toString() { return "DraftMetadataEditCommand[redacted]"; }
    }
    enum Decision { ACCEPTED, DENIED, CONFLICT, UNAVAILABLE }
    record Outcome(Decision decision, Integer draftVersion, Long editEpoch) {}
    private static Outcome none(Decision decision) { return new Outcome(decision, null, null); }

    Outcome edit(Command command) {
        Objects.requireNonNull(command);
        var result = runner.run((session, now) -> execute(session, now, command));
        return result instanceof AdmissionTransactionRunner.Committed<Outcome> committed
                ? committed.value() : none(Decision.UNAVAILABLE);
    }

    private Outcome execute(ClientSession session, Instant now, Command command) {
        String org = command.organizationId(), workflow = command.workflowId(), actorRef = command.actorRef();
        if (!authority.canAdministerPublication(session, org, actorRef)) return none(Decision.DENIED);
        Object expectedId = ObjectId.isValid(workflow) ? new ObjectId(workflow) : workflow;
        var point = expectedId instanceof ObjectId ? or(eq("_id",expectedId),eq("_id",workflow)) : eq("_id",workflow);
        var definitions = db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS);
        var rows = definitions.find(session,and(point,eq("organizationId",org)))
                .projection(include("_id","organizationId","name","status","publishedVersion","draftVersion","hasUnpublishedChanges"))
                .collation(com.mongodb.client.model.Collation.builder().locale("simple").build())
                .hintString("_id_").limit(2).maxTime(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS).into(new ArrayList<>());
        if (rows.size()!=1) return none(Decision.DENIED);
        var def=rows.getFirst();
        if (!expectedId.equals(def.get("_id")) || !org.equals(def.get("organizationId"))
                || !(def.get("name") instanceof String currentName)
                || !(def.get("draftVersion") instanceof Integer draft) || draft < 1
                || !(def.get("hasUnpublishedChanges") instanceof Boolean changed))
            return none(Decision.DENIED);
        Object status = def.get("status"), pin = def.get("publishedVersion");
        if ("PUBLISHED".equals(status)) {
            if (!(pin instanceof Integer version) || version < 1 || authority.resolveNew(session,
                    new ManualAdmissionStore.Command(org,actorRef,workflow,version,"draft-edit-probe")) == null)
                return none(Decision.DENIED);
        } else if (!"DRAFT".equals(status) || pin != null) return none(Decision.DENIED);
        String guardId = epochKey(org, workflow);
        var epochs = db.getCollection(EPOCHS);
        Document epochRow = epochs.find(session,and(eq("_id",guardId),eq("organizationId",org),eq("workflowId",workflow))).hintString("_id_").maxTime(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS).first();
        if (epochRow == null || !guardId.equals(epochRow.get("_id")) || !org.equals(epochRow.get("organizationId"))
                || !workflow.equals(epochRow.get("workflowId")) || !Integer.valueOf(1).equals(epochRow.get("protocol"))
                || !"READY".equals(epochRow.get("state")) || !(epochRow.get("draftVersion") instanceof Integer guardDraft)
                || !Integer.valueOf(draft).equals(guardDraft) || !(epochRow.get("editEpoch") instanceof Long epoch)
                || epoch < 1 || epoch == Long.MAX_VALUE || draft == Integer.MAX_VALUE)
            return none(Decision.UNAVAILABLE);
        if (draft != command.expectedDraftVersion() || epoch != command.expectedEditEpoch()
                || currentName.equals(command.nextName())) return none(Decision.CONFLICT);
        // All denials above are mutation-free. Both source guards, workflow epoch,
        // exact mapped draft fields and canonical audit writes share this transaction.
        sourceFence.fenceMutation(session,List.of(ScopedSourceWriteFence.Scope.actor(actor.userId()),
                ScopedSourceWriteFence.Scope.organization(org)));
        int nextDraft = draft + 1;
        long nextEpoch = epoch + 1;
        if (epochs.updateOne(session,and(eq("_id",guardId),eq("organizationId",org),eq("workflowId",workflow),
                eq("state","READY"),eq("protocol",1),eq("draftVersion",draft),eq("editEpoch",epoch)),
                combine(set("draftVersion",nextDraft),set("editEpoch",nextEpoch))).getModifiedCount()!=1)
            throw new IllegalStateException("Draft epoch changed");
        if (definitions.updateOne(session,and(eq("_id",expectedId),eq("organizationId",org),eq("status",status),
                eq("publishedVersion",pin),eq("draftVersion",draft),eq("name",currentName),eq("hasUnpublishedChanges",changed)),
                combine(set("name",command.nextName()),set("draftVersion",nextDraft),set("hasUnpublishedChanges",true)))
                .getModifiedCount()!=1) throw new IllegalStateException("Mapped draft changed");
        String event = UUID.randomUUID().toString();
        Date time = Date.from(now);
        db.getCollection(ManualAdmissionStore.JOURNAL).insertOne(session,new Document("_id",event).append("eventId",event)
                .append("schemaVersion",1).append("partitionType","VERIFIED_ORG").append("partitionScopeId",org)
                .append("organizationId",org).append("operationEventKey",identity.digest("draft-name-edit-event-v1",guardId,Long.toString(nextEpoch)))
                .append("operationId",event).append("correlationId",event).append("domain","WORKFLOW")
                .append("action","DRAFT_NAME_EDIT_QA").append("source","ADMIN").append("producer","draft-metadata-edit")
                .append("actorKind","USER").append("actorRef",actorRef).append("resourceType","WORKFLOW_DEFINITION")
                .append("resourceId",workflow).append("workflowId",workflow).append("workflowVersion",pin)
                .append("outcome","ACCEPTED").append("metadata",new Document("previousDraftVersion",draft)
                        .append("draftVersion",nextDraft).append("previousEditEpoch",epoch).append("editEpoch",nextEpoch))
                .append("occurredAt",time).append("recordedAt",time));
        db.getCollection(ManualAdmissionStore.DELIVERY).insertOne(session,new Document("_id",event).append("schemaVersion",1)
                .append("partitionType","VERIFIED_ORG").append("partitionScopeId",org).append("eventId",event)
                .append("sinkId","CANONICAL_PROJECTION").append("status","PENDING").append("dueAt",time)
                .append("attempts",0L).append("publisherFence",0L));
        return new Outcome(Decision.ACCEPTED,nextDraft,nextEpoch);
    }

    String epochKey(String org,String workflow) { return identity.digest("draft-edit-epoch-v1",org,workflow); }
    private static boolean opaque(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{1,128}")
                && (!ObjectId.isValid(id) || id.equals(new ObjectId(id).toHexString()));
    }
}
