package com.app.persistence.mcp;

import com.app.common.model.mcp.McpServicePrincipalVerifier;
import com.app.common.model.mcp.McpServicePrincipalVerifier.Scope;
import com.mongodb.*;
import com.mongodb.client.*;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.set;
import static com.app.persistence.mcp.MongoMcpGrantLookup.*;

class MongoMcpGrantLookupIT {
    @Test void consistentAuthorityDeniesStaleCrossTenantRevokedAndMalformed() {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        int number = Integer.parseInt(port);
        assertTrue(number > 0 && number <= 65535);
        try (MongoClient client = MongoClients.create("mongodb://127.0.0.1:" + number
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&serverSelectionTimeoutMS=5000&connectTimeoutMS=5000&socketTimeoutMS=10000")) {
            Document hello = client.getDatabase("admin").runCommand(new Document("hello",1));
            assertEquals("wap-qa-rs",hello.getString("setName"));
            assertEquals(List.of("qa-mongo-rs:27017"),hello.getList("hosts",String.class));
            assertEquals(Boolean.TRUE,hello.getBoolean("isWritablePrimary"));
            var db = client.getDatabase("wap_qa_mcp_" + UUID.randomUUID().toString().replace("-",""))
                    .withWriteConcern(WriteConcern.MAJORITY.withJournal(true));
            try {
                for (String collection : List.of(TOKENS,CREDENTIALS,ORGANIZATIONS,SUBJECTS)) db.createCollection(collection);
                byte[] secret = new byte[32]; Arrays.fill(secret,(byte)17);
                String token = "wap_mcp_v1_" + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
                String digest = McpServicePrincipalVerifier.digestForLookup(token).orElseThrow();
                Instant now = Instant.parse("2026-12-30T12:00:00Z");
                db.getCollection(TOKENS).insertOne(new Document("_id",digest).append("schemaVersion",1).append("credentialId","cred")
                        .append("organizationId","org-a").append("credentialRevision",7L).append("revoked",false)
                        .append("notBefore",Date.from(now.minusSeconds(1))).append("expiresAt",Date.from(now.plusSeconds(60))));
                db.getCollection(CREDENTIALS).insertOne(new Document("_id","cred").append("schemaVersion",1).append("organizationId","org-a")
                        .append("subjectId","subject").append("revision",7L).append("policyRevision",4L)
                        .append("subjectRevision",3L).append("currentDigest",digest).append("enabled",true)
                        .append("scopes",List.of("DISCOVER","INVOKE")));
                db.getCollection(ORGANIZATIONS).insertOne(new Document("_id","org-a").append("schemaVersion",1).append("revision",4L)
                        .append("enabled",true).append("inboundEnabled",true).append("scopes",List.of("DISCOVER","INVOKE")));
                db.getCollection(SUBJECTS).insertOne(new Document("_id","org-a:subject").append("schemaVersion",1).append("organizationId","org-a")
                        .append("subjectId","subject").append("revision",3L).append("enabled",true)
                        .append("scopes",List.of("DISCOVER")));
                var lookup = new MongoMcpGrantLookup(client,db);
                var verifier = new McpServicePrincipalVerifier(lookup,Clock.fixed(now,ZoneOffset.UTC));
                var principal = verifier.verify(token,Scope.DISCOVER).orElseThrow();
                assertEquals("org-a",principal.organizationId());
                assertEquals("subject",principal.subjectId());
                assertEquals(Set.of(Scope.DISCOVER),principal.scopes());
                assertTrue(verifier.verify(token,Scope.INVOKE).isEmpty());

                // Digest ledger unique even with revoked rows.
                var tokens = db.getCollection(TOKENS);
                tokens.updateOne(eq("_id",digest),set("revoked",true));
                assertTrue(verifier.verify(token,Scope.DISCOVER).isEmpty());
                assertEquals(1,tokens.countDocuments());
                assertEquals(11000,assertThrows(MongoWriteException.class,
                        () -> tokens.insertOne(new Document("_id",digest))).getCode());
                // All subsequent direct edits are synthetic fault injection, never permissible production writers.
                tokens.updateOne(eq("_id",digest),set("revoked",false));
                tokens.updateOne(eq("_id",digest),set("organizationId","org-b"));
                assertTrue(verifier.verify(token,Scope.DISCOVER).isEmpty());
                tokens.updateOne(eq("_id",digest),set("organizationId","org-a"));
                tokens.updateOne(eq("_id",digest),set("credentialRevision",7)); // BSON Int32, not Int64
                assertTrue(verifier.verify(token,Scope.DISCOVER).isEmpty());
                tokens.updateOne(eq("_id",digest),set("credentialRevision",7L));
                tokens.updateOne(eq("_id",digest),set("schemaVersion",2));
                assertTrue(verifier.verify(token,Scope.DISCOVER).isEmpty());
                tokens.updateOne(eq("_id",digest),set("schemaVersion",1));
                var creds = db.getCollection(CREDENTIALS);
                var orgs = db.getCollection(ORGANIZATIONS);
                var subjects = db.getCollection(SUBJECTS);
                orgs.updateOne(eq("_id","org-a"),set("revision",5L));
                assertTrue(verifier.verify(token,Scope.DISCOVER).isEmpty());
                creds.updateOne(eq("_id","cred"),set("policyRevision",5L));
                assertTrue(verifier.verify(token,Scope.DISCOVER).isPresent());
                subjects.updateOne(eq("_id","org-a:subject"),set("revision",4L));
                assertTrue(verifier.verify(token,Scope.DISCOVER).isEmpty());
                creds.updateOne(eq("_id","cred"),set("subjectRevision",4L));
                subjects.updateOne(eq("_id","org-a:subject"),set("organizationId","org-b"));
                assertTrue(verifier.verify(token,Scope.DISCOVER).isEmpty());
                subjects.updateOne(eq("_id","org-a:subject"),set("organizationId","org-a"));
                subjects.updateOne(eq("_id","org-a:subject"),set("enabled",false));
                assertTrue(verifier.verify(token,Scope.DISCOVER).isEmpty());
                subjects.updateOne(eq("_id","org-a:subject"),set("enabled",true));
                creds.updateOne(eq("_id","cred"),set("revision",8L));
                assertTrue(verifier.verify(token,Scope.DISCOVER).isEmpty());
                creds.updateOne(eq("_id","cred"),set("revision",7L));
                creds.updateOne(eq("_id","cred"),set("currentDigest","0".repeat(64)));
                assertTrue(verifier.verify(token,Scope.DISCOVER).isEmpty());
                creds.updateOne(eq("_id","cred"),set("currentDigest",digest));
                subjects.updateOne(eq("_id","org-a:subject"),set("scopes",List.of("DISCOVER","UNKNOWN")));
                assertTrue(verifier.verify(token,Scope.DISCOVER).isEmpty());
                subjects.updateOne(eq("_id","org-a:subject"),set("scopes",List.of("DISCOVER")));
                assertTrue(verifier.verify(token,Scope.DISCOVER).isPresent());
                System.out.println("PASS: real snapshot lookup intersects scopes; duplicate/revoked/stale/cross-tenant/malformed authority denied");
            } finally { db.drop(); }
        }
    }
}
