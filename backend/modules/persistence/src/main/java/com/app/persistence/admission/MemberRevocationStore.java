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
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.mongodb.client.model.Filters.*;
import static com.mongodb.client.model.Projections.include;
import static com.mongodb.client.model.Updates.inc;

/**
 * QA-only mapped non-admin member revocation. Does not alter account/session records,
 * admin memberships, invitations, credentials, roles or live organization services.
 */
final class MemberRevocationStore {
    static final String GRANTS = "qa_member_management_grants";
    static final String OPERATIONS = "qa_member_management_operations";
    private final MongoDatabase db;
    private final AdmissionTransactionRunner runner;
    private final AdmissionHmac identity;
    private final ScopedSourceWriteFence sourceFence;
    private final MongoManualAdmissionAuthorization authority;
    private final MongoManualAdmissionAuthorization.VerifiedActor actor;
    private final long timeoutMs;

    private MemberRevocationStore(MongoClient client,String name,Clock clock,AdmissionTransactionRunner.Limits limits,
            byte[] key,MongoManualAdmissionAuthorization.VerifiedActor actor,
            MongoManualAdmissionAuthorization authority,long timeoutMs) {
        db=client.getDatabase(name).withReadPreference(ReadPreference.primary())
                .withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
        runner=new AdmissionTransactionRunner(client,clock,limits);
        identity=new AdmissionHmac(key); sourceFence=new ScopedSourceWriteFence(client,name);
        this.actor=actor; this.authority=authority; this.timeoutMs=timeoutMs;
    }
    static Optional<MemberRevocationStore> openVerified(MongoClient client,String name,Clock clock,
            AdmissionTransactionRunner.Limits limits,byte[] key,MongoManualAdmissionAuthorization.VerifiedActor actor,Duration queryTimeout) {
        if(name==null || !name.matches("wap_qa_member_revoke_[a-f0-9]{32}")) return Optional.empty();
        return MongoManualAdmissionAuthorization.openVerified(client,name,actor,queryTimeout)
                .map(auth->new MemberRevocationStore(client,name,clock,limits,key,actor,auth,queryTimeout.toMillis()));
    }

    record Command(String organizationId,String actorRef,ObjectId targetUser,ObjectId membership,long grantRevision,String idempotencyKey) {
        Command {
            if(organizationId==null || !organizationId.matches("[A-Za-z0-9_-]{1,128}")
                    || actorRef==null || !actorRef.matches("[a-f0-9]{24}") || targetUser==null || membership==null
                    || grantRevision<1 || idempotencyKey==null || !idempotencyKey.matches("[A-Za-z0-9_-]{1,128}"))
                throw new IllegalArgumentException("Invalid scoped member revocation");
        }
        @Override public String toString(){return "MemberRevocationCommand[redacted]";}
    }
    enum Decision { ACCEPTED, REPLAYED, DENIED, CONFLICT, UNAVAILABLE }
    record Outcome(Decision decision,String eventId) {}
    private static Outcome none(Decision d){return new Outcome(d,null);}

    Outcome revoke(Command cmd) {
        Objects.requireNonNull(cmd);
        String operation=identity.digest("qa-member-revoke",cmd.organizationId(),cmd.actorRef(),cmd.idempotencyKey());
        String fingerprint=identity.digest("qa-member-revoke-fingerprint",cmd.organizationId(),cmd.actorRef(),
                cmd.targetUser().toHexString(),cmd.membership().toHexString(),Long.toString(cmd.grantRevision()));
        var result=runner.run((session,now)->execute(session,now,cmd,operation,fingerprint));
        return result instanceof AdmissionTransactionRunner.Committed<Outcome> committed
                ? committed.value():none(Decision.UNAVAILABLE);
    }

    private Outcome execute(ClientSession session,Instant now,Command cmd,String operation,String fingerprint){
        String org=cmd.organizationId(), actorRef=cmd.actorRef();
        if(actor.userId().equals(cmd.targetUser()) || !authority.canAdministerPublication(session,org,actorRef))
            return none(Decision.DENIED);
        String grantId=grantKey(org,actorRef);
        var grants=db.getCollection(GRANTS);
        var grant=grants.find(session,and(eq("_id",grantId),eq("organizationId",org),eq("actorRef",actorRef)))
                .hintString("_id_").maxTime(timeoutMs,TimeUnit.MILLISECONDS).first();
        if(grant==null || !grantId.equals(grant.get("_id")) || !org.equals(grant.get("organizationId"))
                || !actorRef.equals(grant.get("actorRef")) || !"ACTIVE".equals(grant.get("state"))
                || !Boolean.TRUE.equals(grant.get("canRevokeMember")) || !Long.valueOf(cmd.grantRevision()).equals(grant.get("revision"))
                || !(grant.get("fence") instanceof Long fence) || fence<0 || fence==Long.MAX_VALUE) return none(Decision.DENIED);
        var accountRows=db.getCollection(CollectionNames.USER_ACCOUNTS).find(session,
                or(eq("_id",cmd.targetUser()),eq("_id",cmd.targetUser().toHexString())))
                .projection(include("_id","signInMethod","platformAdmin")).hintString("_id_").limit(2)
                .maxTime(timeoutMs,TimeUnit.MILLISECONDS).into(new java.util.ArrayList<>());
        if(accountRows.size()!=1) return none(Decision.DENIED);
        var account=accountRows.getFirst();
        if(!cmd.targetUser().equals(account.get("_id")) || !"OAUTH".equals(account.get("signInMethod"))
                || !Boolean.FALSE.equals(account.get("platformAdmin"))) return none(Decision.DENIED);

        var members=db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS);
        var membershipRows=members.find(session,and(eq("organizationId",org),eq("userId",cmd.targetUser())))
                .projection(include("_id","organizationId","userId","role"))
                .collation(com.mongodb.client.model.Collation.builder().locale("simple").build())
                .hintString(MongoManualAdmissionAuthorization.MEMBER_INDEX).maxTime(timeoutMs,TimeUnit.MILLISECONDS)
                .limit(2).into(new java.util.ArrayList<>());
        var operations=db.getCollection(OPERATIONS);
        var prior=operations.find(session,and(eq("_id",operation),eq("organizationId",org),eq("actorRef",actorRef)))
                .hintString("_id_").maxTime(timeoutMs,TimeUnit.MILLISECONDS).first();
        if(prior!=null){
            if(!operation.equals(prior.get("_id")) || !org.equals(prior.get("organizationId")) || !actorRef.equals(prior.get("actorRef"))
                    || !Integer.valueOf(1).equals(prior.get("schemaVersion"))) return none(Decision.DENIED);
            if(!fingerprint.equals(prior.get("fingerprint"))) return none(Decision.CONFLICT);
            if(!cmd.targetUser().equals(prior.get("targetUser")) || !cmd.membership().equals(prior.get("membership"))
                    || !(prior.get("eventId") instanceof String event) || !event.matches("[a-f0-9-]{36}")
                    || !(prior.get("acceptedAt") instanceof Date acceptedAt) || !membershipRows.isEmpty()) return none(Decision.DENIED);
            var journal=db.getCollection(ManualAdmissionStore.JOURNAL).find(session,and(eq("_id",event),eq("partitionScopeId",org))).first();
            var delivery=db.getCollection(ManualAdmissionStore.DELIVERY).find(session,and(eq("_id",event),eq("partitionScopeId",org))).first();
            if(journal==null || delivery==null || !event.equals(journal.get("eventId")) || !event.equals(delivery.get("eventId"))
                    || !"VERIFIED_ORG".equals(journal.get("partitionType")) || !"VERIFIED_ORG".equals(delivery.get("partitionType"))
                    || !org.equals(journal.get("organizationId")) || !org.equals(journal.get("partitionScopeId"))
                    || !org.equals(delivery.get("partitionScopeId")) || !actorRef.equals(journal.get("actorRef"))
                    || !cmd.membership().toHexString().equals(journal.get("resourceId")) || !"MEMBER_REVOKE_QA".equals(journal.get("action"))
                    || !"ACCEPTED".equals(journal.get("outcome")) || !acceptedAt.equals(journal.get("recordedAt"))
                    || !identity.digest("qa-member-revoke-event",operation).equals(journal.get("operationEventKey"))
                    || !new Document("previousRole","MEMBER").append("targetUserRef",cmd.targetUser().toHexString()).equals(journal.get("metadata"))
                    || !"CANONICAL_PROJECTION".equals(delivery.get("sinkId"))) return none(Decision.UNAVAILABLE);
            // Reauthorize replay with the same source/grant protocol; no duplicate operation or audit.
            sourceFence.fenceAdmission(session,actor); touchGrant(session,cmd,grantId,fence);
            return new Outcome(Decision.REPLAYED,event);
        }
        if(membershipRows.size()!=1) return none(Decision.DENIED);
        var membership=membershipRows.getFirst();
        if(!cmd.membership().equals(membership.get("_id")) || !org.equals(membership.get("organizationId"))
                || !cmd.targetUser().equals(membership.get("userId")) || !"MEMBER".equals(membership.get("role")))
            return none(Decision.DENIED); // all admins, including the last one, are excluded.
        sourceFence.fenceMutation(session,List.of(ScopedSourceWriteFence.Scope.actor(actor.userId()),
                ScopedSourceWriteFence.Scope.actor(cmd.targetUser()),ScopedSourceWriteFence.Scope.organization(org)));
        touchGrant(session,cmd,grantId,fence);
        if(members.deleteOne(session,and(eq("_id",cmd.membership()),eq("organizationId",org),
                eq("userId",cmd.targetUser()),eq("role","MEMBER"))).getDeletedCount()!=1)
            throw new IllegalStateException("Mapped membership changed");
        String event=UUID.randomUUID().toString();
        Date time=Date.from(now);
        operations.insertOne(session,new Document("_id",operation).append("schemaVersion",1)
                .append("organizationId",org).append("actorRef",actorRef).append("targetUser",cmd.targetUser())
                .append("membership",cmd.membership()).append("fingerprint",fingerprint).append("eventId",event).append("acceptedAt",time));
        db.getCollection(ManualAdmissionStore.JOURNAL).insertOne(session,new Document("_id",event).append("eventId",event)
                .append("schemaVersion",1).append("partitionType","VERIFIED_ORG").append("partitionScopeId",org)
                .append("organizationId",org).append("operationEventKey",identity.digest("qa-member-revoke-event",operation))
                .append("operationId",event).append("correlationId",event).append("domain","ORGANIZATION")
                .append("action","MEMBER_REVOKE_QA").append("source","ADMIN").append("producer","member-revocation")
                .append("actorKind","USER").append("actorRef",actorRef).append("resourceType","ORGANIZATION_MEMBERSHIP")
                .append("resourceId",cmd.membership().toHexString()).append("outcome","ACCEPTED")
                .append("metadata",new Document("previousRole","MEMBER").append("targetUserRef",cmd.targetUser().toHexString()))
                .append("occurredAt",time).append("recordedAt",time));
        db.getCollection(ManualAdmissionStore.DELIVERY).insertOne(session,new Document("_id",event).append("schemaVersion",1)
                .append("partitionType","VERIFIED_ORG").append("partitionScopeId",org).append("eventId",event)
                .append("sinkId","CANONICAL_PROJECTION").append("status","PENDING").append("dueAt",time)
                .append("attempts",0L).append("publisherFence",0L));
        return new Outcome(Decision.ACCEPTED,event);
    }

    private void touchGrant(ClientSession session,Command cmd,String id,long fence){
        if(db.getCollection(GRANTS).updateOne(session,and(eq("_id",id),eq("organizationId",cmd.organizationId()),
                eq("actorRef",cmd.actorRef()),eq("state","ACTIVE"),eq("canRevokeMember",true),
                eq("revision",cmd.grantRevision()),eq("fence",fence)),inc("fence",1L)).getModifiedCount()!=1)
            throw new IllegalStateException("Management grant changed");
    }
    String grantKey(String org,String actorRef){return identity.digest("qa-member-management-grant",org,actorRef);}
}
