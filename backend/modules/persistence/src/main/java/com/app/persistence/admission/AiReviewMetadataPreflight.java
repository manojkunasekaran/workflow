package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.app.common.entity.ConnectionStatus;
import com.app.common.entity.CredentialScope;
import com.app.common.enums.WorkflowStatus;
import com.app.common.model.ai.AiReviewAuthority;
import com.app.common.model.ai.AiDraftProposalParser;
import com.app.common.model.ai.AiProposalPreviewProjection;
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
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Projections.include;

/**
 * Mapped source preflight for proposal review. No provider authorization, grant,
 * provider call, credential values, full graph or source write. The current product
 * has no coordinated draft/credential epochs or AI review grant. An exact metadata
 * match cannot authorize provider invocation; the local validation operation only
 * returns a closed projection of the caller-supplied skeleton.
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
        if (!matchesDraft(session,context,request.workflowId(),request.draftVersion(),now)) return false;
        String org=actor.organizationId(), owner=actor.userId();

        Document credential=mapped(session,CollectionNames.INTEGRATION_CREDENTIALS,request.credentialId(),org,
                "_id","organizationId","userId","credentialScope","connectorId","connectionStatus");
        return credential!=null && owner.equals(credential.get("userId"))
                && CredentialScope.PERSONAL.name().equals(credential.get("credentialScope"))
                && ConnectionStatus.ACTIVE.name().equals(credential.get("connectionStatus"))
                // Same six exact connector IDs as the existing runtime binding, including azure_openai.
                // Connection metadata does not prove key usability or provider authority.
                && request.provider().name().toLowerCase(Locale.ROOT).equals(credential.get("connectorId"));
    }

    /**
     * Validate a supplied skeleton only. No credential selection, provider call, authority
     * ticket, graph read, source change or application. Parsing occurs in the same bounded
     * read-only transaction as the current draft/session/organization-role observation.
     */
    AiProposalValidationStore.Result validateDraft(SourceAuthorityPreparation.BoundContext context,
                                                   String workflowId, int draftVersion, byte[] proposal) {
        if (context == null || workflowId == null || !workflowId.matches("[A-Za-z0-9_-]{1,128}")
                || !canonical(workflowId) || draftVersion < 1 || proposal == null
                || proposal.length > AiDraftProposalParser.Limits.defaults().maxBytes()) {
            return AiProposalValidationStore.Denied.INSTANCE;
        }
        // Caller cannot mutate the bounded request bytes during the transaction.
        byte[] bounded = proposal.clone();
        try {
            var result = transactions.run((session, now) -> {
                if (!matchesDraft(session, context, workflowId, draftVersion, now))
                    return (AiProposalValidationStore.Result) AiProposalValidationStore.Denied.INSTANCE;
                return new AiDraftProposalParser(AiDraftProposalParser.Limits.defaults()).parse(bounded)
                        .flatMap(AiProposalPreviewProjection::fromCandidate)
                        .<AiProposalValidationStore.Result>map(AiProposalValidationStore.Validated::new)
                        .orElse(AiProposalValidationStore.Invalid.INSTANCE);
            });
            return result instanceof AdmissionTransactionRunner.Committed<?> committed
                    && committed.value() instanceof AiProposalValidationStore.Result validated
                    ? validated : AiProposalValidationStore.Denied.INSTANCE;
        } finally {
            Arrays.fill(bounded, (byte) 0);
        }
    }

    private boolean matchesDraft(ClientSession session, SourceAuthorityPreparation.BoundContext context,
                                 String workflowId, int draftVersion, Instant now) {
        // This is only a coherent snapshot, not a grant or a revocation fence.
        if (!source.hasCurrentOrganizationAdmin(session,context,now)) return false;
        Document draft=mapped(session,CollectionNames.WORKFLOW_DEFINITIONS,workflowId,context.organization(),
                "_id","organizationId","status","draftVersion","publishedVersion");
        return draft!=null && WorkflowStatus.DRAFT.name().equals(draft.get("status"))
                && draft.get("publishedVersion")==null
                && Integer.valueOf(draftVersion).equals(draft.get("draftVersion"));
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
