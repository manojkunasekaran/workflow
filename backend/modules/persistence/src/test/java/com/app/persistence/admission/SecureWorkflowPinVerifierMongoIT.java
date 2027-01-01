package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.app.persistence.config.properties.WorkflowPersistenceProperties;
import com.app.persistence.service.SecureWorkflowPinVerifier;
import com.mongodb.ConnectionString;
import com.mongodb.client.MongoClients;
import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.util.List;
import java.util.UUID;

import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

class SecureWorkflowPinVerifierMongoIT {

    @Test
    void mappedMixedIdsPagedMetadataAndExactSnapshotsFailClosedWithoutWrites() {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        assertTrue(Integer.parseInt(port)>0 && Integer.parseInt(port)<=65535);
        var uri = new ConnectionString("mongodb://127.0.0.1:"+port
                +"/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                +"&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                +"&connectTimeoutMS=5000&socketTimeoutMS=10000");
        try (var client = MongoClients.create(uri)) {
            Document hello = client.getDatabase("admin").runCommand(new Document("hello",1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            String database = "wap_qa_secure_pins_" + UUID.randomUUID().toString().replace("-", "");
            var db = client.getDatabase(database);
            var config = new WorkflowPersistenceProperties();
            var verifier = new SecureWorkflowPinVerifier(new MongoTemplate(client, database), config);
            try {
                // Fresh database, no implicit collection creation.
                assertDoesNotThrow(verifier::verify);
                assertNull(db.listCollectionNames().first());
                db.createCollection(CollectionNames.WORKFLOW_DEFINITIONS);
                db.createCollection(CollectionNames.WORKFLOW_VERSIONS);
                var definitions = db.getCollection(CollectionNames.WORKFLOW_DEFINITIONS);
                var versions = db.getCollection(CollectionNames.WORKFLOW_VERSIONS);
                versions.createIndex(new Document("organizationId",1).append("workflowDefinitionId",1).append("version",1),
                        new IndexOptions().name("org_workflow_version_unique").unique(true));
                String org = "personal-" + new ObjectId().toHexString();
                for (int i=0; i<130; i++) {
                    definitions.insertOne(new Document("_id","draft-"+i).append("organizationId",org).append("status","DRAFT")
                            // Deliberately not a deserializable graph: secure check only verifies pin metadata.
                            .append("tasks",new Document("synthetic","not a graph")));
                }
                definitions.insertOne(new Document("_id","draft_"+UUID.randomUUID()).append("status","PUBLISHED"));
                ObjectId objectWorkflow = new ObjectId();
                String namedWorkflow = "published-named";
                definitions.insertOne(published(objectWorkflow,org));
                definitions.insertOne(published(namedWorkflow,org));
                versions.insertOne(snapshot("version-named", org, namedWorkflow));
                ObjectId objectSnapshot = new ObjectId();
                versions.insertOne(snapshot(objectSnapshot, org, objectWorkflow.toHexString()));
                long definitionCount = definitions.countDocuments();
                assertDoesNotThrow(verifier::verify);
                assertEquals(definitionCount, definitions.countDocuments());
                assertEquals(2, versions.countDocuments());

                // A ceiling is a startup error, never silent success.
                config.getSecurePinScan().setMaxDocuments(128);
                assertTrue(assertThrows(IllegalStateException.class,verifier::verify).getMessage().contains("ceiling"));
                config.getSecurePinScan().setMaxDocuments(100_000);

                // Last BSON type's row is not skipped by a keyset type bracket.
                versions.updateOne(eq("_id",objectSnapshot),set("snapshotType","PRE_RESTORE_BACKUP"));
                assertTrue(assertThrows(IllegalStateException.class,verifier::verify).getMessage().contains("snapshot authority"));
                versions.updateOne(eq("_id",objectSnapshot),set("snapshotType","PUBLISHED"));
                versions.updateOne(eq("_id",objectSnapshot),set("version",1L));
                assertTrue(assertThrows(IllegalStateException.class,verifier::verify).getMessage().contains("snapshot authority"));
                versions.updateOne(eq("_id",objectSnapshot),set("version",1));
                versions.updateOne(eq("_id",objectSnapshot),set("organizationId","foreign-org"));
                assertTrue(assertThrows(IllegalStateException.class,verifier::verify).getMessage().contains("snapshot authority"));
                versions.updateOne(eq("_id",objectSnapshot),set("organizationId",org));

                // Raw 24-hex string ID would map ambiguously in Spring Data.
                String unmapped = new ObjectId().toHexString();
                definitions.insertOne(new Document("_id",unmapped).append("organizationId",org).append("status","DRAFT"));
                assertTrue(assertThrows(IllegalStateException.class,verifier::verify).getMessage().contains("authority is incomplete"));
                definitions.deleteOne(eq("_id",unmapped)); // Synthetic QA record only.
                assertDoesNotThrow(verifier::verify);
                assertEquals(definitionCount, definitions.countDocuments());
                assertEquals(2, versions.countDocuments());

                definitions.updateOne(eq("_id",namedWorkflow),set("publishedVersion",0));
                assertTrue(assertThrows(IllegalStateException.class,verifier::verify).getMessage().contains("authority is incomplete"));
                definitions.updateOne(eq("_id",namedWorkflow),set("publishedVersion",1));
                definitions.updateOne(eq("_id",namedWorkflow),set("status","DRAFT"));
                assertTrue(assertThrows(IllegalStateException.class,verifier::verify).getMessage().contains("authority is incomplete"));
            } finally {
                db.drop(); // Dedicated randomly named QA fixture only.
            }
        }
    }

    private static Document published(Object id,String org) {
        return new Document("_id",id).append("organizationId",org).append("status","PUBLISHED").append("publishedVersion",1);
    }

    private static Document snapshot(Object id,String org,String workflow) {
        return new Document("_id",id).append("organizationId",org).append("workflowDefinitionId",workflow)
                .append("version",1).append("snapshotType","PUBLISHED").append("tasks",List.of("synthetic"));
    }
}
