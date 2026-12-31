package com.app.persistence.ai;

import com.app.common.model.ai.AiDraftProposalParser;
import com.app.common.model.ai.AiProposalPreviewProjection;
import com.app.common.model.ai.AiReviewAuthority;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.Date;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import static com.app.common.model.ai.AiReviewAuthority.*;
import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Updates.*;

/**
 * QA ONLY: two explicitly committed metadata transitions surround an in-process
 * controlled provider fixture. No real network, auth, key, prompt or apply route.
 * Any unconfirmed commit/failure is unavailable; STARTED remains frozen, never replay.
 */
final class MongoAuditedAiReviewFixture {
    static final String OPERATIONS="qa_ai_review_operations";
    static final String JOURNAL="qa_ai_review_journal";
    static final String DELIVERY="qa_ai_review_delivery";
    private static final TransactionOptions TX=TransactionOptions.builder()
            .readPreference(ReadPreference.primary()).readConcern(ReadConcern.SNAPSHOT)
            .writeConcern(WriteConcern.MAJORITY.withJournal(true)).build();
    /** Returns an exclusively owned temporary buffer to this fixture. */
    @FunctionalInterface interface ControlledResponse { byte[] response(); }
    private final MongoClient client;
    private final MongoDatabase db;
    private final MongoAiReviewFixtureReader reader;
    private final Clock clock;

    MongoAuditedAiReviewFixture(MongoClient client,String database,Actor actor,Duration timeout,Clock clock) {
        this.reader=new MongoAiReviewFixtureReader(client,database,actor,timeout);
        this.client=client;this.db=client.getDatabase(database).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        this.clock=Objects.requireNonNull(clock);
    }

    Optional<AiProposalPreviewProjection.Preview> review(Actor actor,Request request,UUID operation,
            BooleanSupplier cancelled, ControlledResponse provider) {
        if (actor==null||request==null||operation==null||cancelled==null||provider==null) return Optional.empty();
        try {
            if(cancelled.getAsBoolean()) return Optional.empty();
            String id=identity(actor,request,operation);
            var initial=transaction(session->{
                var source=reader.readWithin(session,actor,request);
                if(source.isEmpty()||cancelled.getAsBoolean()||db.getCollection(OPERATIONS)
                        .find(session,eq("_id",id)).projection(new Document("_id",1)).first()!=null) return Optional.empty();
                if(!fence(session,actor,request,source.get())) return Optional.empty();
                db.getCollection(OPERATIONS).insertOne(session,new Document("_id",id)
                        .append("organizationId",actor.organizationId()).append("actorId",actor.userId())
                        .append("workflowId",request.workflowId()).append("draftVersion",request.draftVersion())
                        .append("state","STARTED").append("createdAt",Date.from(clock.instant())));
                audit(session,actor,request,id,"REVIEW_STARTED");
                return source;
            });
            if(initial.isEmpty()||cancelled.getAsBoolean()) return Optional.empty();
            // Only confirmed pre-audit transaction can reach this fixture callback.
            // The in-memory ticket cannot be sent to a provider or persisted. To complete,
            // a separate fresh snapshot is injected into the same gate below.
            var current=new java.util.concurrent.atomic.AtomicReference<>(initial);
            var gate=new AiReviewAuthority((a,r)->current.get(),AiDraftProposalParser.Limits.defaults());
            var ticket=gate.begin(actor,request).orElseThrow();
            if(cancelled.getAsBoolean()) {gate.discard(ticket);return Optional.empty();}
            byte[] output=provider.response(); // test-only, no credentials or prompt
            try {
                if(cancelled.getAsBoolean()) return Optional.empty();
                var preview=transaction(session->{
                    var fresh=reader.readWithin(session,actor,request);
                    if(fresh.isEmpty()||!initial.equals(fresh)||cancelled.getAsBoolean()) return Optional.empty();
                    current.set(fresh);
                    var projected=gate.complete(actor,ticket,output);
                    if(projected.isEmpty()||cancelled.getAsBoolean()||!fence(session,actor,request,fresh.get())) return Optional.empty();
                    if(db.getCollection(OPERATIONS).updateOne(session,and(eq("_id",id),
                            eq("organizationId",actor.organizationId()),eq("actorId",actor.userId()),
                            eq("workflowId",request.workflowId()),eq("draftVersion",request.draftVersion()),eq("state","STARTED")),
                            combine(set("state","REVIEW_READY"),set("completedAt",Date.from(clock.instant())))).getModifiedCount()!=1)
                        throw unavailable();
                    audit(session,actor,request,id,"REVIEW_READY");
                    if(cancelled.getAsBoolean()) throw unavailable();
                    return projected;
                });
                return cancelled.getAsBoolean()?Optional.empty():preview;
            } finally {
                gate.discard(ticket);
                if(output!=null) java.util.Arrays.fill(output,(byte)0);
            }
        } catch(RuntimeException denied) {return Optional.empty();}
    }

    /** The same fixture guard is touched by source writers; check precise scalar serial and epochs. */
    private boolean fence(ClientSession session,Actor actor,Request request,Snapshot snapshot) {
        var guards=db.getCollection(MongoAiReviewFixtureReader.GUARDS);
        var id=MongoAiReviewFixtureReader.guardId(actor,request);
        var exact=and(eq("_id",id),eq("organizationId",actor.organizationId()),eq("actorId",actor.userId()),
                eq("workflowId",request.workflowId()),eq("credentialId",request.credentialId()),
                eq("fixtureReady",true),eq("reviewGranted",true),eq("editEpoch",snapshot.editEpoch()),
                eq("authorityEpoch",snapshot.authorityEpoch()),eq("credentialEpoch",snapshot.credentialEpoch()));
        var row=guards.find(session,exact).projection(new Document("reviewSerial",1))
                .maxTime(2000,TimeUnit.MILLISECONDS).first();
        if(row==null||!(row.get("reviewSerial") instanceof Long serial)||serial<0||serial==Long.MAX_VALUE) return false;
        if(guards.updateOne(session,and(exact,eq("reviewSerial",serial)),inc("reviewSerial",1L)).getModifiedCount()!=1)
            throw unavailable();
        return true;
    }

    private void audit(ClientSession session,Actor actor,Request request,String id,String action) {
        String event=id+":"+action;
        db.getCollection(JOURNAL).insertOne(session,new Document("_id",event)
                .append("organizationId",actor.organizationId()).append("actorId",actor.userId())
                .append("workflowId",request.workflowId()).append("draftVersion",request.draftVersion())
                .append("correlationId",id).append("action",action).append("recordedAt",Date.from(clock.instant())));
        db.getCollection(DELIVERY).insertOne(session,new Document("_id",event)
                .append("organizationId",actor.organizationId()).append("eventId",event).append("state","PENDING"));
    }

    private <T> Optional<T> transaction(Function<ClientSession,Optional<T>> work) {
        try(var session=client.startSession()) {
            session.startTransaction(TX);
            try {
                var value=work.apply(session);
                if(value.isEmpty()) {session.abortTransaction();return Optional.empty();}
                session.commitTransaction(); // never retry unknown result; no callback/projection
                return value;
            } finally {
                if(session.hasActiveTransaction()) session.abortTransaction();
            }
        } catch(RuntimeException unavailable) {return Optional.empty();}
    }

    private static String identity(Actor actor,Request request,UUID operation) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
                String.join(":",actor.organizationId(),actor.userId(),request.workflowId(),operation.toString())
                        .getBytes(StandardCharsets.US_ASCII))); }
        catch(NoSuchAlgorithmException impossible) {throw unavailable();}
    }
    private static IllegalStateException unavailable(){return new IllegalStateException("Review unavailable");}
}
