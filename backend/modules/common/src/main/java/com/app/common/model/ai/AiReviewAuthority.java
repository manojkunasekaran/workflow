package com.app.common.model.ai;

import com.app.common.entity.CredentialScope;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Dormant review-only authority boundary. No transport, token validation, credential
 * decryption, provider call, persistence or workflow mutation. Only a trusted server
 * adapter may supply Actor and Reader. Until authoritative writer epochs and scoped
 * reads exist, there must be no adapter registered in an application.
 */
public final class AiReviewAuthority {
    public enum Provider { OPENAI, GROQ, MISTRAL, ANTHROPIC, GEMINI, AZURE_OPENAI }

    /** Authentication is owned by the existing security layer, not this record. */
    public record Actor(String organizationId, String userId) {
        public Actor { requireId(organizationId); requireId(userId); }
        @Override public String toString() { return "AiReviewActor[redacted]"; }
    }

    /** The caller cannot specify an organization or owner independently of Actor. */
    public record Request(String workflowId, int draftVersion, long editEpoch,
                          String credentialId, Provider provider) {
        public Request {
            requireId(workflowId); requireId(credentialId);
            if (draftVersion < 1 || editEpoch < 1 || provider == null) throw invalid();
        }
        @Override public String toString() { return "AiReviewRequest[redacted]"; }
    }

    /**
     * One coherent, authoritative server read. Epochs must advance on ALL relevant
     * mutations; draftVersion alone does not establish draft immutability. Positive
     * epochs are necessary but not proof of real writer coordination.
     */
    public record Snapshot(Actor actor, String workflowId, int draftVersion, long editEpoch,
                           long authorityEpoch, boolean editable, boolean mayReview,
                           String credentialId, Provider provider, CredentialScope credentialScope,
                           String credentialOrganization, String credentialOwner,
                           long credentialEpoch, boolean credentialActive) {
        @Override public String toString() { return "AiReviewSnapshot[redacted]"; }
    }

    @FunctionalInterface
    public interface Reader {
        /** Must use exact tenant-scoped source queries and trusted auth/current epochs.
         * Missing, ambiguous, unavailable, or unauthorized must return empty.
         * Never decrypt credentials or load user prompt/provider output here.
         */
        Optional<Snapshot> read(Actor actor, Request request);
    }

    private enum AttemptState { OPEN, CLAIMED, CLOSED }

    /** One in-process review attempt; never serialize, cache, or accept from a client. */
    public static final class Ticket {
        private final AiReviewAuthority issuer;
        private final Actor actor;
        private final Request request;
        private final Snapshot snapshot;
        private final AtomicReference<AttemptState> state = new AtomicReference<>(AttemptState.OPEN);
        private Ticket(AiReviewAuthority issuer, Actor actor, Request request, Snapshot snapshot) {
            this.issuer = issuer;
            this.actor = actor;
            this.request = request;
            this.snapshot = snapshot;
        }
        @Override public String toString() { return "AiReviewTicket[redacted]"; }
    }

    private final Reader reader;
    private final AiDraftProposalParser parser;

    public AiReviewAuthority(Reader reader, AiDraftProposalParser.Limits limits) {
        this.reader = Objects.requireNonNull(reader);
        this.parser = new AiDraftProposalParser(limits);
    }

    /** Authorize a review attempt before any future provider transport. No transport exists here. */
    public Optional<Ticket> begin(Actor actor, Request request) {
        return readExact(actor, request).map(snapshot -> new Ticket(this, actor, request, snapshot));
    }

    /**
     * Consume once even on invalid output or changed authority. Only the trusted
     * correlation adapter may pass the actual matching provider response here;
     * this is not proof of response provenance. No raw output is retained.
     *
     * The final authoritative read takes place after parsing, immediately before
     * projection. This observes a coherent snapshot, not a revocation fence across
     * the network. A future transport must coordinate authority and generation.
     */
    public Optional<AiProposalPreviewProjection.Preview> complete(Actor actor, Ticket ticket, byte[] providerOutput) {
        if (ticket == null || ticket.issuer != this || !ticket.actor.equals(actor)
                || !ticket.state.compareAndSet(AttemptState.OPEN, AttemptState.CLAIMED)) return Optional.empty();
        try {
            var candidate = parser.parse(providerOutput);
            if (candidate.isEmpty()) return Optional.empty();
            var fresh = readExact(actor, ticket.request);
            if (fresh.isEmpty() || !ticket.snapshot.equals(fresh.get())) return Optional.empty();
            var projection = AiProposalPreviewProjection.fromCandidate(candidate.get());
            return ticket.state.compareAndSet(AttemptState.CLAIMED, AttemptState.CLOSED)
                    ? projection : Optional.empty();
        } finally {
            ticket.state.set(AttemptState.CLOSED);
        }
    }

    /** Abandonment before the completion CAS suppresses projection; later delivery needs UI generation checks. */
    public void discard(Ticket ticket) {
        if (ticket != null && ticket.issuer == this) ticket.state.set(AttemptState.CLOSED);
    }

    private Optional<Snapshot> readExact(Actor actor, Request request) {
        if (actor == null || request == null) return Optional.empty();
        try {
            return reader.read(actor, request).filter(snapshot ->
                    actor.equals(snapshot.actor())
                    && request.workflowId().equals(snapshot.workflowId())
                    && request.draftVersion() == snapshot.draftVersion()
                    && request.editEpoch() == snapshot.editEpoch()
                    && snapshot.authorityEpoch() > 0 && snapshot.editable() && snapshot.mayReview()
                    && request.credentialId().equals(snapshot.credentialId())
                    && request.provider() == snapshot.provider()
                    // First slice intentionally requires a personal key; shared and
                    // platform keys must not fall back or broaden implicit access.
                    && snapshot.credentialScope() == CredentialScope.PERSONAL
                    && actor.organizationId().equals(snapshot.credentialOrganization())
                    && actor.userId().equals(snapshot.credentialOwner())
                    && snapshot.credentialEpoch() > 0 && snapshot.credentialActive());
        } catch (RuntimeException unavailable) {
            return Optional.empty(); // generic deny, no exception payload or identifiers
        }
    }

    private static void requireId(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]{1,128}")) throw invalid();
    }
    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid review identity");
    }
}
