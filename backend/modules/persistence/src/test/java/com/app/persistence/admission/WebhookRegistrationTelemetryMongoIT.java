package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.app.common.constant.TriggerRegistrationStatus;
import com.app.common.entity.TriggerRegistration;
import com.app.common.model.trigger.TriggerType;
import com.app.persistence.repository.TriggerRegistrationRepository;
import com.mongodb.ConnectionString;
import com.mongodb.client.MongoClients;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.combine;
import static com.mongodb.client.model.Updates.set;
import static org.junit.jupiter.api.Assertions.*;

class WebhookRegistrationTelemetryMongoIT {
    @Test
    void actualMappedTelemetryCannotDisableRestoreRotateOrOverflowRegistration() throws Exception {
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
            String name = "wap_qa_webhook_telemetry_" + UUID.randomUUID().toString().replace("-", "");
            var db = client.getDatabase(name);
            try {
                db.createCollection(CollectionNames.TRIGGER_REGISTRATIONS);
                var repo = new MongoRepositoryFactory(new MongoTemplate(client, name))
                        .getRepository(TriggerRegistrationRepository.class);
                String reg = UUID.randomUUID().toString(), oldHash = "a".repeat(64), newHash = "b".repeat(64);
                Instant now = Instant.parse("2027-01-01T11:00:00Z");
                repo.save(TriggerRegistration.builder().id(reg).workflowDefinitionId("wf-1")
                        .triggerType(TriggerType.WEBHOOK).status(TriggerRegistrationStatus.ACTIVE)
                        .callbackTokenHash(oldHash).callbackTokenEncrypted("synthetic-old-envelope").signingSecret("synthetic-signing")
                        .consecutiveFailures(4).build());
                // More than the previous public failure lifecycle threshold:
                // one aggregate, no status changes or log collection growth.
                for (int i = 0; i < 10; i++)
                    assertEquals(1L, repo.recordActiveWebhookVerificationFailure(reg, "wf-1", oldHash,
                            now.plusSeconds(i), "Webhook verification failed", Long.MAX_VALUE));
                var active = repo.findById(reg).orElseThrow();
                assertEquals(TriggerRegistrationStatus.ACTIVE, active.getStatus());
                assertEquals(4, active.getConsecutiveFailures());
                assertEquals(10L, active.getVerificationFailureCount());
                assertEquals("Webhook verification failed", active.getLastVerificationFailureReason());
                assertEquals(0L, db.getCollection(CollectionNames.TRIGGER_WEBHOOK_LOGS).countDocuments());

                // A request resolves the old token while another worker rotates
                // registration capability. The old request's later telemetry
                // must neither mutate the new capability nor resurrect it.
                CountDownLatch rotated = new CountDownLatch(1);
                var registrations = db.getCollection(CollectionNames.TRIGGER_REGISTRATIONS);
                try (var pool = Executors.newFixedThreadPool(2)) {
                    var rotation = pool.submit(() -> {
                        registrations.updateOne(eq("_id", reg), combine(set("callbackTokenHash", newHash),
                                set("callbackTokenEncrypted", "synthetic-new-envelope"), set("signingSecret", "synthetic-new-signing")));
                        rotated.countDown();
                    });
                    var stale = pool.submit(() -> {
                        assertTrue(rotated.await(10, TimeUnit.SECONDS));
                        assertEquals(0L, repo.recordActiveWebhookInbound(reg, "wf-1", oldHash, now.plusSeconds(20)));
                        assertEquals(0L, repo.recordActiveWebhookVerificationFailure(reg, "wf-1", oldHash,
                                now.plusSeconds(20), "Webhook verification failed", Long.MAX_VALUE));
                        return true;
                    });
                    rotation.get(15, TimeUnit.SECONDS);
                    assertTrue(stale.get(15, TimeUnit.SECONDS));
                }
                var afterRotation = repo.findById(reg).orElseThrow();
                assertEquals(newHash, afterRotation.getCallbackTokenHash());
                assertEquals("synthetic-new-envelope", afterRotation.getCallbackTokenEncrypted());
                assertEquals("synthetic-new-signing", afterRotation.getSigningSecret());
                assertEquals(10L, afterRotation.getVerificationFailureCount());
                assertEquals(1L, repo.recordActiveWebhookInbound(reg, "wf-1", newHash, now.plusSeconds(21)));
                assertEquals(0, repo.findById(reg).orElseThrow().getConsecutiveFailures());
                assertEquals(10L, repo.findById(reg).orElseThrow().getVerificationFailureCount());

                registrations.updateOne(eq("_id", reg), set("verificationFailureCount", Long.MAX_VALUE));
                assertEquals(0L, repo.recordActiveWebhookVerificationFailure(reg, "wf-1", newHash,
                        now.plusSeconds(22), "Webhook verification failed", Long.MAX_VALUE));
                assertEquals(Long.MAX_VALUE, repo.findById(reg).orElseThrow().getVerificationFailureCount());
                registrations.updateOne(eq("_id", reg), set("status", "ERROR"));
                assertEquals(0L, repo.recordActiveWebhookInbound(reg, "wf-1", newHash, now.plusSeconds(23)));
                assertEquals(0L, repo.recordActiveWebhookVerificationFailure(reg, "wf-1", newHash,
                        now.plusSeconds(23), "Webhook verification failed", Long.MAX_VALUE));
                assertEquals(TriggerRegistrationStatus.ERROR, repo.findById(reg).orElseThrow().getStatus());
            } finally { db.drop(); }
        }
    }
}
