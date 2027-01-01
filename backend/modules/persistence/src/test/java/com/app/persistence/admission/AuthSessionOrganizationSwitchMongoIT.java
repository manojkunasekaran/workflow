package com.app.persistence.admission;

import com.app.common.constant.CollectionNames;
import com.app.common.entity.AuthSession;
import com.app.common.auth.AuthenticationProtocol;
import com.app.persistence.repository.AuthSessionRepository;
import com.mongodb.ConnectionString;
import com.mongodb.client.MongoClients;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class AuthSessionOrganizationSwitchMongoIT {
    @Test
    void actualMappedSwitchCannotRestoreRevokedExpiredForeignOrConcurrentlySwitchedSession() throws Exception {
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
            String name = "wap_qa_session_switch_" + UUID.randomUUID().toString().replace("-", "");
            var db = client.getDatabase(name);
            try {
                db.createCollection(CollectionNames.AUTH_SESSIONS);
                var repo = new MongoRepositoryFactory(new MongoTemplate(client, name))
                        .getRepository(AuthSessionRepository.class);
                var user = new ObjectId();
                Instant now = Instant.parse("2027-01-01T11:00:00Z");
                Instant expiry = now.plusSeconds(600);
                var session = new AuthSession();
                session.setId("a".repeat(64));
                session.setUserId(user);
                session.setActiveOrganizationId("org-a");
                session.setExpiresAt(expiry);
                session.setCreatedAt(now.minusSeconds(20));
                var protocol = AuthenticationProtocol.OIDC_ID_TOKEN_V1;
                String epoch = UUID.randomUUID().toString();
                session.setAuthenticationProtocol(protocol);
                session.setAuthenticationGrantEpoch(epoch);
                repo.insert(session);
                assertEquals(0L, repo.switchLiveOrganization(session.getId(), new ObjectId(), "org-a", now, "org-b", protocol, epoch));
                assertEquals(0L, repo.switchLiveOrganization(session.getId(), user, "org-not-current", now, "org-b", protocol, epoch));
                assertEquals(0L, repo.switchLiveOrganization(session.getId(), user, "org-a", now, "org-b",
                        AuthenticationProtocol.DEMO_V1, epoch));
                assertEquals(0L, repo.switchLiveOrganization(session.getId(), user, "org-a", now, "org-b",
                        protocol, UUID.randomUUID().toString()));
                assertEquals(1L, repo.switchLiveOrganization(session.getId(), user, "org-a", now, "org-b", protocol, epoch));
                var switched = repo.findById(session.getId()).orElseThrow();
                assertEquals("org-b", switched.getActiveOrganizationId());
                assertEquals(expiry, switched.getExpiresAt());
                assertEquals(session.getCreatedAt(), switched.getCreatedAt());
                assertEquals(user, switched.getUserId());
                assertEquals(protocol, switched.getAuthenticationProtocol());
                assertEquals(epoch, switched.getAuthenticationGrantEpoch());
                assertEquals(0L, repo.switchLiveOrganization(session.getId(), user, "org-a", now, "org-c", protocol, epoch));
                assertEquals(0L, repo.switchLiveOrganization(session.getId(), user, "org-b", expiry, "org-c", protocol, epoch));
                CountDownLatch deleted = new CountDownLatch(1);
                try (var pool = Executors.newFixedThreadPool(2)) {
                    var revocation = pool.submit(() -> {
                        assertEquals(1L, repo.deleteByUserId(user));
                        deleted.countDown();
                    });
                    var staleSwitch = pool.submit(() -> {
                        assertTrue(deleted.await(10, TimeUnit.SECONDS));
                        return repo.switchLiveOrganization(session.getId(), user, "org-b", now, "org-c", protocol, epoch);
                    });
                    revocation.get(15, TimeUnit.SECONDS);
                    assertEquals(0L, staleSwitch.get(15, TimeUnit.SECONDS));
                }
                assertTrue(repo.findById(session.getId()).isEmpty());
                assertEquals(0L, repo.count());
            } finally {
                db.drop();
            }
        }
    }
}
