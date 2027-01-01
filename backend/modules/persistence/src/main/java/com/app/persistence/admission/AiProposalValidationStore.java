package com.app.persistence.admission;

import com.app.common.model.ai.AiProposalPreviewProjection;
import com.mongodb.ClientSessionOptions;
import com.mongodb.client.MongoClient;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.springframework.data.mongodb.MongoDatabaseFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.Objects;

/**
 * Read-only validation of a supplied proposal against a current tenant draft.
 * No provider, credential, authorization ticket, epoch fabrication or workflow write.
 */
public final class AiProposalValidationStore {
    public sealed interface Result permits Validated, Invalid, Denied {}
    public record Validated(AiProposalPreviewProjection.Preview projection) implements Result {
        public Validated { Objects.requireNonNull(projection); }
    }
    public enum Invalid implements Result { INSTANCE }
    public enum Denied implements Result { INSTANCE }

    private final AiReviewMetadataPreflight preflight;

    public AiProposalValidationStore(MongoClient client, MongoDatabaseFactory factory) {
        this(client, factory, Clock.systemUTC());
    }

    AiProposalValidationStore(MongoClient client, MongoDatabaseFactory factory, Clock clock) {
        // Bind the same Spring-managed database and Mongo client; a session from
        // another client cannot execute this driver's read-only ping.
        try {
            String database = factory.getMongoDatabase().getName();
            try (var session = factory.getSession(ClientSessionOptions.builder().build())) {
                Document reply = client.getDatabase(database).runCommand(session, new Document("ping", 1));
                if (!(reply.get("ok") instanceof Number ok) || ok.doubleValue() != 1.0)
                    throw unavailable();
            }
            preflight = new AiReviewMetadataPreflight(client, database, clock,
                    new AdmissionTransactionRunner.Limits(1, 1, Duration.ofSeconds(10)));
        } catch (RuntimeException failure) {
            throw unavailable();
        }
    }

    /** Actor, tenant and hash are from verified server session context, never from a caller DTO. */
    public Result validate(ObjectId actor, String organization, String sessionHash,
                           String workflowId, int draftVersion, byte[] proposal) {
        try {
            return preflight.validateDraft(new SourceAuthorityPreparation.BoundContext(actor, organization, sessionHash),
                    workflowId, draftVersion, proposal);
        } catch (RuntimeException denied) {
            return Denied.INSTANCE;
        }
    }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("Proposal validation unavailable");
    }
}
