package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.app.common.entity.ConnectionStatus;
import com.app.common.entity.CredentialScope;
import com.app.common.enums.WorkflowStatus;
import com.app.common.model.ai.AiReviewAuthority;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Collation;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Projections.include;

/**
 * Dormant migration/preflight reader of the actual mapped source. No authorization,
 * grant, bean, API, provider call, credentials, full graph, or source write. The
 * current product has no coordinated draft/credential epochs or review grant.
 * Even an exact metadata match is permanently non-authorizing in this version.
 */
final class AiReviewMetadataPreflight {
    enum Result { DENIED_OR_UNAVAILABLE, MATCHED_METADATA_NOT_AUTHORIZED }

    private static final Collation BINARY = Collation.builder().locale("simple").build();
    private final MongoDatabase db;
    private final SourceAuthorityPreparation source;
    private final AdmissionTransactionRunner transactions;

    AiReviewMetadataPreflight(MongoClient client, String database, Clock clock,
                              AdmissionTransactionRunner.Limits limits) {
        db = Objects.requireNonNull(client).getDatabase(database)
                .withReadPreference(ReadPreference.primary()).withReadConcern(ReadConcern.MAJORITY)
                .withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        source = new SourceAuthorityPreparation(client,database);
        transactions = new AdmissionTransactionRunner(client,clock,limits);
    }

    /** BoundContext must originate from verified server session context, never an HTTP DTO.
     * A positive metadata diagnostic cannot be consumed as AiReviewAuthority.Reader.
     * No source revision is fabricated from draftVersion, timestamps or PREPARED/READY rows.
     */
    Result inspect(SourceAuthorityPreparation.BoundContext context, AiReviewAuthority.Actor actor,
                   AiReviewAuthority.Request request) {
        if (context == null || actor == null || request == null
                || !context.actor().toHexString().equals(actor.userId())
                || !context.organization().equals(actor.organizationId())
                || !canonical(request.workflowId()) || !canonical(request.credentialId()))
            return Result.DENIED_OR_UNAVAILABLE;
        var result=transactions.run((session, evaluatedAt)->matches(session,context,actor,request,evaluatedAt)
                ? Result.MATCHED_METADATA_NOT_AUTHORIZED : Result.DENIED_OR_UNAVAILABLE);
        return result instanceof AdmissionTransactionRunner.Committed<?> committed
                && committed.value() == Result.MATCHED_METADATA_NOT_AUTHORIZED
                ? Result.MATCHED_METADATA_NOT_AUTHORIZED : Result.DENIED_OR_UNAVAILABLE;
    }

    private boolean matches(ClientSession session, SourceAuthorityPreparation.BoundContext context,
                            AiReviewAuthority.Actor actor, AiReviewAuthority.Request request, Instant now) {
        // Actual bounded current OAuth/session/org membership check. This restricts
        // the first future slice to non-platform organization administrators; it
        // is NOT yet an explicit AI permission or proof of coordinated auth.
        if (!source.hasCurrentOrganizationAdmin(session,context,now)) return false;
        String org=actor.organizationId(), owner=actor.userId();

        // Mongo projection intentionally excludes workflow tasks, name, inputs,
        // layout, secret-bearing values and credential fields/maps/decryption.
        Document draft=mapped(session,CollectionNames.WORKFLOW_DEFINITIONS,request.workflowId(),org,
                "_id","organizationId","status","draftVersion","publishedVersion");
        if (draft==null || !WorkflowStatus.DRAFT.name().equals(draft.get("status"))
                || draft.get("publishedVersion")!=null
                || !Integer.valueOf(request.draftVersion()).equals(draft.get("draftVersion"))) return false;

        Document credential=mapped(session,CollectionNames.INTEGRATION_CREDENTIALS,request.credentialId(),org,
                "_id","organizationId","userId","credentialScope","connectorId","connectionStatus");
        return credential!=null && owner.equals(credential.get("userId"))
                && CredentialScope.PERSONAL.name().equals(credential.get("credentialScope"))
                && ConnectionStatus.ACTIVE.name().equals(credential.get("connectionStatus"))
                // Same six exact connector IDs as the existing runtime binding, including azure_openai.
                // Connection metadata does not prove key usability or provider authority.
                && request.provider().name().toLowerCase(Locale.ROOT).equals(credential.get("connectorId"));
    }

    private Document mapped(ClientSession session,String collection,String id,String org,String... fields) {
        Object expected=ObjectId.isValid(id)?new ObjectId(id):id;
        Bson filter=expected instanceof ObjectId?or(eq("_id",expected),eq("_id",id)):eq("_id",id);
        var rows=db.getCollection(collection).find(session,and(filter,eq("organizationId",org)))
                .projection(include(fields)).collation(BINARY).hintString("_id_").limit(2)
                .maxTime(5,TimeUnit.SECONDS).into(new ArrayList<>());
        if (rows.size()!=1) return null;
        Document row=rows.getFirst();
        return expected.equals(row.get("_id")) && org.equals(row.get("organizationId"))?row:null;
    }

    private static boolean canonical(String id) {
        return id!=null && (!ObjectId.isValid(id) || id.equals(new ObjectId(id).toHexString()));
    }
}
