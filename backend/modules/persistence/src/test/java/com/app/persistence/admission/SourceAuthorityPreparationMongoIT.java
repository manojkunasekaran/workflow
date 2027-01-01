package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.mongodb.ConnectionString;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

/** Real mapped source and explicit non-authorizing preparation. */
class SourceAuthorityPreparationMongoIT {
    @Test
    void mappedSessionRoleAndPreparedGuardsNeverAuthorizeAndNeverReset() {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        assertTrue(Integer.parseInt(port)>0 && Integer.parseInt(port)<=65535);
        var uri = new ConnectionString("mongodb://127.0.0.1:"+port
                +"/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                +"&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                +"&connectTimeoutMS=5000&socketTimeoutMS=10000");
        try (MongoClient client=MongoClients.create(uri)) {
            Document hello=client.getDatabase("admin").runCommand(new Document("hello",1));
            assertEquals("wap-qa-rs",hello.getString("setName"));
            assertEquals(Boolean.TRUE,hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"),hello.getList("hosts",String.class));
            String name="wap_qa_authority_preparation_"+UUID.randomUUID().toString().replace("-","");
            var db=client.getDatabase(name);
            try {
                for (String collection : List.of(CollectionNames.AUTH_SESSIONS,CollectionNames.USER_ACCOUNTS,
                        CollectionNames.ORGANIZATIONS,CollectionNames.ORGANIZATION_MEMBERSHIPS,
                        ScopedSourceWriteFence.COLLECTION)) db.createCollection(collection);
                var actor=new ObjectId();
                var membership=new ObjectId();
                String org=new ObjectId().toHexString();
                String hash="a".repeat(64);
                Instant now=Instant.parse("2026-12-31T06:00:00Z");
                var sessions=db.getCollection(CollectionNames.AUTH_SESSIONS);
                var accounts=db.getCollection(CollectionNames.USER_ACCOUNTS);
                var organizations=db.getCollection(CollectionNames.ORGANIZATIONS);
                var members=db.getCollection(CollectionNames.ORGANIZATION_MEMBERSHIPS);
                var guards=db.getCollection(ScopedSourceWriteFence.COLLECTION);
                members.createIndex(new Document("userId",1).append("organizationId",1),
                        new IndexOptions().name(SourceAuthorityPreparation.MEMBER_INDEX).unique(true));
                sessions.insertOne(new Document("_id",hash).append("userId",actor)
                        .append("activeOrganizationId",org).append("authenticationProtocol", "OIDC_ID_TOKEN_V1")
                        .append("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001").append("expiresAt",Date.from(now.plusSeconds(3600))));
                accounts.insertOne(new Document("_id",actor).append("signInMethod","OAUTH").append("authenticationProtocol", "OIDC_ID_TOKEN_V1")
                        .append("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001").append("platformAdmin",false));
                organizations.insertOne(new Document("_id",new ObjectId(org)));
                members.insertOne(new Document("_id",membership).append("userId",actor)
                        .append("organizationId",org).append("role","MEMBER"));
                var bound=new SourceAuthorityPreparation.BoundContext(actor,org,hash);
                var preparation=new SourceAuthorityPreparation(client,name);
                try (ClientSession s=begin(client)) {
                    assertFalse(preparation.hasCurrentOrganizationAdmin(s,bound,now));
                    assertThrows(ScopedSourceWriteFence.NotReady.class,()->preparation.prepare(s,bound,now));
                    assertFalse(s.hasActiveTransaction());
                }
                assertEquals(0,guards.countDocuments());
                members.updateOne(eq("_id",membership),set("role","ORGANIZATION_ADMIN"));
                try(ClientSession s=begin(client)) {
                    assertThrows(ScopedSourceWriteFence.NotReady.class,()->preparation.prepare(s,bound,now));
                    assertFalse(s.hasActiveTransaction());
                }
                assertEquals(0,guards.countDocuments());
                guards.insertOne(new Document("_id",SourceAuthorityPreparation.PREPARATION_MARKER)
                        .append("state","PREPARATION_SCHEMA").append("protocol",1));
                // Old or mismatched credentials never become source authority just because
                // the actor, membership, tenant and session expiration otherwise match.
                sessions.updateOne(eq("_id",hash), new Document("$unset", new Document("authenticationProtocol", "")));
                try(ClientSession s=begin(client)) {
                    assertFalse(preparation.hasCurrentOrganizationAdmin(s,bound,now));
                    s.abortTransaction();
                }
                sessions.updateOne(eq("_id",hash), set("authenticationProtocol", "OIDC_ID_TOKEN_V1"));
                accounts.updateOne(eq("_id",actor), set("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000002"));
                try(ClientSession s=begin(client)) {
                    assertFalse(preparation.hasCurrentOrganizationAdmin(s,bound,now));
                    s.abortTransaction();
                }
                accounts.updateOne(eq("_id",actor), set("authenticationGrantEpoch", "00000000-0000-0000-0000-000000000001"));
                try(ClientSession s=begin(client)) {
                    assertTrue(preparation.hasCurrentOrganizationAdmin(s,bound,now));
                    assertFalse(preparation.hasCurrentOrganizationAdmin(s,bound,now.plusSeconds(3600)));
                    assertFalse(preparation.hasCurrentOrganizationAdmin(s,
                            new SourceAuthorityPreparation.BoundContext(actor,org,"b".repeat(64)),now));
                    assertFalse(preparation.hasCurrentOrganizationAdmin(s,
                            new SourceAuthorityPreparation.BoundContext(actor,"foreign-org",hash),now));
                    preparation.prepare(s,bound,now);
                    s.commitTransaction();
                }
                assertEquals(3,guards.countDocuments());
                assertEquals(2,guards.countDocuments(eq("state","PREPARED")));
                try(ClientSession s=begin(client)) {
                    preparation.prepare(s,bound,now);
                    s.commitTransaction();
                }
                assertEquals(3,guards.countDocuments());
                var fence=new ScopedSourceWriteFence(client,name);
                try(ClientSession s=begin(client)) {
                    assertThrows(ScopedSourceWriteFence.NotReady.class,()->fence.fenceAdmission(s,actor,org));
                    assertFalse(s.hasActiveTransaction());
                }
                assertEquals(2,guards.countDocuments(eq("state","PREPARED")));
                // An existing retirement cannot be overwritten or reset to PREPARED.
                String orgGuard=ScopedSourceWriteFence.Scope.organization(org).guardId();
                guards.updateOne(eq("_id",orgGuard),set("state","RETIRED"));
                try(ClientSession s=begin(client)) {
                    assertThrows(ScopedSourceWriteFence.NotReady.class,()->preparation.prepare(s,bound,now));
                    assertFalse(s.hasActiveTransaction());
                }
                assertEquals(1,guards.countDocuments(eq("state","RETIRED")));
                accounts.updateOne(eq("_id",actor),set("platformAdmin",true));
                try(ClientSession s=begin(client)) {
                    assertFalse(preparation.hasCurrentOrganizationAdmin(s,bound,now));
                    s.abortTransaction();
                }
                accounts.updateOne(eq("_id",actor),set("platformAdmin",false));
                for (String reserved : List.of("platform-admin-org", "demo-org")) {
                    organizations.insertOne(new Document("_id", reserved));
                    members.insertOne(new Document("_id",new ObjectId()).append("userId",actor)
                            .append("organizationId",reserved).append("role","ORGANIZATION_ADMIN"));
                    sessions.updateOne(eq("_id",hash),set("activeOrganizationId",reserved));
                    try(ClientSession s=begin(client)) {
                        var stale = new SourceAuthorityPreparation.BoundContext(actor,reserved,hash);
                        assertFalse(preparation.hasCurrentOrganizationAdmin(s,stale,now));
                        assertFalse(preparation.hasCurrentOrganizationMember(s,stale,now));
                        s.abortTransaction();
                    }
                }
                sessions.updateOne(eq("_id",hash),set("activeOrganizationId",org));
                sessions.deleteOne(eq("_id",hash));
                try(ClientSession s=begin(client)) {
                    assertFalse(preparation.hasCurrentOrganizationAdmin(s,bound,now));
                    s.abortTransaction();
                }
                assertEquals(0,guards.countDocuments(eq("state","READY")));
            } finally {
                db.drop();
            }
        }
    }

    private static ClientSession begin(MongoClient client) {
        var s=client.startSession();
        s.startTransaction(TransactionOptions.builder().readPreference(ReadPreference.primary())
                .readConcern(ReadConcern.SNAPSHOT).writeConcern(WriteConcern.MAJORITY.withJournal(true)).build());
        return s;
    }
}
