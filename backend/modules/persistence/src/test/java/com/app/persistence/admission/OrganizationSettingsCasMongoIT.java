package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.app.common.entity.Organization;
import com.app.common.model.settings.McpSettings;
import com.app.common.model.settings.OrgAppearanceSettings;
import com.app.common.model.settings.OrgWebhookSettings;
import com.app.persistence.repository.OrganizationRepository;
import com.mongodb.ConnectionString;
import com.mongodb.client.MongoClients;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.mongodb.client.model.Filters.eq;
import static org.junit.jupiter.api.Assertions.*;

class OrganizationSettingsCasMongoIT {
    @Test
    void actualMappedRepositoryCasPreventsStalePolicyAndTokenResurrectionWhilePreservingNamespaces() throws Exception {
        assertEquals("true", System.getProperty("wap.qa.mongodb.required"));
        String port = System.getenv("WAP_QA_ADMISSION_MONGO_PORT");
        assertNotNull(port);
        assertTrue(port.matches("[0-9]{1,5}"));
        assertTrue(Integer.parseInt(port) > 0 && Integer.parseInt(port) <= 65535);
        var uri = new ConnectionString("mongodb://127.0.0.1:" + port
                + "/?directConnection=true&replicaSet=wap-qa-rs&w=majority&journal=true"
                + "&readConcernLevel=majority&serverSelectionTimeoutMS=5000"
                + "&connectTimeoutMS=5000&socketTimeoutMS=10000");
        try (var client = MongoClients.create(uri)) {
            var hello = client.getDatabase("admin").runCommand(new Document("hello", 1));
            assertEquals("wap-qa-rs", hello.getString("setName"));
            assertEquals(Boolean.TRUE, hello.getBoolean("isWritablePrimary"));
            assertEquals(List.of("qa-mongo-rs:27017"), hello.getList("hosts", String.class));
            String name = "wap_qa_org_settings_" + UUID.randomUUID().toString().replace("-", "");
            var db = client.getDatabase(name);
            try {
                db.createCollection(CollectionNames.ORGANIZATIONS);
                var template = new MongoTemplate(client, name);
                var repository = new MongoRepositoryFactory(template).getRepository(OrganizationRepository.class);
                String id = UUID.randomUUID().toString();
                Instant now = Instant.parse("2027-01-01T11:00:00Z");
                Organization org = new Organization();
                org.setId(id);
                org.setName("Original");
                org.setSettings(Map.of("webhooks", Map.of("allowOpenWebhooks", true),
                        "mcp", Map.of("authTokenEncrypted", "synthetic-old"),
                        "appearance", Map.of("accentPresetId", "blue"),
                        "unknown", Map.of("nested", "preserved")));
                repository.save(org);
                Organization stale = repository.findById(id).orElseThrow();
                assertNull(stale.getSettingsRevision());

                assertEquals(1L, repository.compareAndSetWebhookSettings(id, null,
                        OrgWebhookSettings.builder().allowOpenWebhooks(false).build(), 1L, now));
                assertEquals(0L, repository.compareAndSetWebhookSettings(id, stale.getSettingsRevision(),
                        OrgWebhookSettings.builder().allowOpenWebhooks(true).build(), 1L, now.plusSeconds(1)));
                assertEquals(0L, repository.compareAndSetMcpSettings(id, stale.getSettingsRevision(),
                        McpSettings.builder().authTokenEncrypted("synthetic-stale").build(), 1L, now.plusSeconds(1)));
                assertEquals(1L, repository.compareAndSetMcpSettings(id, 1L,
                        McpSettings.builder().authTokenEncrypted("synthetic-rotated").build(), 2L, now.plusSeconds(2)));
                assertEquals(0L, repository.compareAndSetMcpSettings(id, 1L,
                        McpSettings.builder().authTokenEncrypted("synthetic-old").build(), 2L, now.plusSeconds(3)));
                assertEquals(1L, repository.updateDisplayName(id, "Renamed", now.plusSeconds(4)));

                var collection = db.getCollection(CollectionNames.ORGANIZATIONS);
                Document mapped = collection.find(eq("_id", id)).first();
                assertNotNull(mapped);
                assertEquals("Renamed", mapped.getString("name"));
                assertEquals(2L, mapped.getLong("settingsRevision"));
                Document settings = mapped.get("settings", Document.class);
                assertEquals(Boolean.FALSE, settings.get("webhooks", Document.class).getBoolean("allowOpenWebhooks"));
                assertEquals("synthetic-rotated", settings.get("mcp", Document.class).getString("authTokenEncrypted"));
                assertEquals("blue", settings.get("appearance", Document.class).getString("accentPresetId"));
                assertEquals("preserved", settings.get("unknown", Document.class).getString("nested"));

                // Two valid typed writers observe the same revision. Exactly one
                // commits; the stale caller may reload, never overwrite.
                CountDownLatch start = new CountDownLatch(1);
                try (var executor = Executors.newFixedThreadPool(2)) {
                    var appearance = executor.submit(() -> {
                        start.await();
                        return repository.compareAndSetAppearanceSettings(id, 2L,
                                OrgAppearanceSettings.builder().accentPresetId("teal").build(), 3L, now.plusSeconds(5));
                    });
                    var mcp = executor.submit(() -> {
                        start.await();
                        return repository.compareAndSetMcpSettings(id, 2L,
                                McpSettings.builder().authTokenEncrypted("synthetic-new").build(), 3L, now.plusSeconds(5));
                    });
                    start.countDown();
                    assertEquals(1L, appearance.get(15, TimeUnit.SECONDS) + mcp.get(15, TimeUnit.SECONDS));
                }
                Document after = collection.find(eq("_id", id)).first();
                assertEquals(3L, after.getLong("settingsRevision"));
                assertEquals(Boolean.FALSE, after.get("settings", Document.class)
                        .get("webhooks", Document.class).getBoolean("allowOpenWebhooks"));

                // Explicit null legacy parent can initialize only once, without
                // replacing a subsequently created namespace.
                String legacy = UUID.randomUUID().toString();
                collection.insertOne(new Document("_id", legacy).append("name", "Legacy").append("settings", null));
                assertEquals(1L, repository.initializeWebhookSettings(legacy, null,
                        OrgWebhookSettings.builder().allowOpenWebhooks(false).build(), 1L, now));
                assertEquals(0L, repository.initializeMcpSettings(legacy, null,
                        McpSettings.builder().authTokenEncrypted("synthetic-stale").build(), 1L, now));
                assertEquals(1L, repository.compareAndSetAppearanceSettings(legacy, 1L,
                        OrgAppearanceSettings.builder().accentPresetId("blue").build(), 2L, now.plusSeconds(1)));
                Document legacySettings = collection.find(eq("_id", legacy)).first().get("settings", Document.class);
                assertEquals(Boolean.FALSE, legacySettings.get("webhooks", Document.class).getBoolean("allowOpenWebhooks"));
                assertFalse(legacySettings.containsKey("mcp"));
                assertEquals("blue", legacySettings.get("appearance", Document.class).getString("accentPresetId"));
            } finally { db.drop(); }
        }
    }
}
