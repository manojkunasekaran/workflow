package com.app.persistence.repository;

import com.app.common.entity.ConnectionStatus;
import com.app.common.entity.CredentialScope;
import com.app.common.entity.IntegrationCredential;
import com.mongodb.ConnectionString;
import com.mongodb.client.MongoClients;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Uses only the explicitly opted-in CI loopback replica and a random synthetic database. */
class CredentialMutationStoreMongoIT {
    @Test
    void realCasCannotOverwriteAnotherRevisionScopeOrDeletedCredential() {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        int number = Integer.parseInt(port);
        assertTrue(number > 0 && number <= 65535);
        ConnectionString uri = new ConnectionString("mongodb://127.0.0.1:" + number
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                + "&connectTimeoutMS=5000&socketTimeoutMS=10000");

        try (var client = MongoClients.create(uri)) {
            Document hello = client.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            String databaseName = "wap_qa_credential_cas_" + UUID.randomUUID().toString().replace("-", "");
            var database = client.getDatabase(databaseName);
            try {
                var mongo = new MongoTemplate(client, databaseName);
                var store = new CredentialMutationStore(mongo);
                var original = new IntegrationCredential();
                original.setId("synthetic-credential");
                original.setName("Original");
                original.setOrganizationId("org-a");
                original.setCredentialScope(CredentialScope.ORG_SHARED);
                original.setConnectorId("synthetic-provider");
                original.setType("API_KEY");
                original.setCredentials(Map.of("key", "synthetic-ciphertext"));
                original.setCreatedBy("original-author");
                mongo.insert(original);

                var duplicate = new IntegrationCredential();
                duplicate.setId(original.getId());
                duplicate.setOrganizationId("org-b");
                assertThrows(DuplicateKeyException.class, () -> mongo.insert(duplicate));
                assertEquals("org-a", mongo.findById(original.getId(), IntegrationCredential.class).getOrganizationId());

                var firstView = mongo.findById(original.getId(), IntegrationCredential.class);
                var staleView = mongo.findById(original.getId(), IntegrationCredential.class);
                assertNull(firstView.getWriteRevision()); // Legacy absence matches only before the first CAS.
                var updated = store.edit(firstView, "Renamed", Map.of("key", "synthetic-new-ciphertext"), true,
                        "tenant-actor").orElseThrow();
                assertNotNull(updated.getWriteRevision());
                assertEquals("original-author", updated.getCreatedBy());
                assertEquals("tenant-actor", updated.getLastModifiedBy());
                assertEquals("org-a", updated.getOrganizationId());
                assertEquals("synthetic-provider", updated.getConnectorId());
                assertEquals(Map.of("key", "synthetic-new-ciphertext"), updated.getCredentials());
                assertEquals(ConnectionStatus.UNKNOWN, updated.getConnectionStatus());
                assertTrue(store.verify(staleView, ConnectionStatus.ACTIVE, "Stale verification", "tenant-actor").isEmpty());
                assertFalse(store.delete(staleView));

                // Simulate another authority changing scope without touching revision. The revision
                // is not the only predicate: a stale organization/owner/scope cannot mutate the row.
                Query row = Query.query(Criteria.where("_id").is(original.getId()));
                mongo.updateFirst(row, new Update().set("organizationId", "org-b")
                        .set("credentialScope", CredentialScope.PERSONAL).set("userId", "other-owner"),
                        IntegrationCredential.class);
                assertTrue(store.edit(updated, "Wrong tenant", null, false, "tenant-actor").isEmpty());
                assertFalse(store.delete(updated));

                var current = mongo.findById(original.getId(), IntegrationCredential.class);
                assertEquals("org-b", current.getOrganizationId());
                assertTrue(store.delete(current));
                assertTrue(store.verify(current, ConnectionStatus.ACTIVE, "Deleted", "other-owner").isEmpty());
                assertNull(mongo.findById(original.getId(), IntegrationCredential.class));
            } finally {
                database.drop();
            }
        }
    }
}
