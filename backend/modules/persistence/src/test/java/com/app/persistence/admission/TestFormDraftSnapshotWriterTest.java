package com.app.persistence.admission;

import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class TestFormDraftSnapshotWriterTest {
    private static final Instant NOW = Instant.parse("2027-01-01T10:00:00Z");
    private static final String ORG = "org-1", WORKFLOW = "wf-1";
    private static final String REG = UUID.randomUUID().toString(), SNAP = UUID.randomUUID().toString();
    private final SourceAuthorityPreparation.BoundContext actor =
            new SourceAuthorityPreparation.BoundContext(new ObjectId(), ORG, "a".repeat(64));

    @Test
    void exactTestRevisionYieldsSeparateOpaqueGraphWithoutHistoryNumberOrRegistrationSecret() {
        Document snapshot = project(registration(), draft());
        assertEquals(SNAP, snapshot.getString("_id"));
        assertEquals("TEST_DRAFT", snapshot.getString("snapshotType"));
        assertEquals(1, snapshot.getInteger("protocol"));
        assertEquals(ORG, snapshot.getString("organizationId"));
        assertEquals(WORKFLOW, snapshot.getString("workflowDefinitionId"));
        assertEquals(REG, snapshot.getString("registrationId"));
        assertEquals(7, snapshot.getInteger("sourceDraftVersion"));
        assertEquals(Date.from(NOW), snapshot.getDate("registrationUpdatedAt"));
        assertEquals("intake-test", snapshot.getString("slug"));
        assertEquals("form", snapshot.getString("name"));
        assertEquals(List.of(new Document("taskId", "t1")), snapshot.get("tasks"));
        assertFalse(snapshot.containsKey("version"));
        assertFalse(snapshot.containsKey("publishedVersion"));
        assertFalse(snapshot.containsKey("sessionSigningSecret"));
        assertFalse(snapshot.containsKey("unrelatedMetadata"));
        assertFalse(snapshot.containsKey("status"));
    }

    @Test
    void legacyMismatchedForeignInactiveOrFutureRegistrationCannotProduceSnapshot() {
        var invalid = List.of(
                registration().append("sourceDraftVersion", null),
                registration().append("sourceDraftVersion", 6),
                registration().append("organizationId", "other"),
                registration().append("workflowDefinitionId", "other"),
                registration().append("active", false),
                registration().append("environment", "PROD"),
                registration().append("slug", "foreign-test"),
                registration().append("updatedAt", Date.from(NOW.plusSeconds(1))));
        for (Document reg : invalid)
            assertThrows(ScopedSourceWriteFence.NotReady.class, () -> project(reg, draft()));
        assertThrows(ScopedSourceWriteFence.NotReady.class, () -> project(registration(), draft().append("organizationId", "other")));
        assertThrows(ScopedSourceWriteFence.NotReady.class, () -> project(registration(), draft().append("trigger", new Document("type", "MANUAL"))));
    }

    private Document project(Document registration, Document draft) {
        return TestFormDraftSnapshotWriter.project(actor, WORKFLOW, REG, SNAP, registration, draft, NOW);
    }

    private static Document registration() {
        return new Document("_id", REG).append("organizationId", ORG).append("workflowDefinitionId", WORKFLOW)
                .append("environment", "TEST").append("active", true).append("slug", "intake-test")
                .append("sourceDraftVersion", 7).append("updatedAt", Date.from(NOW))
                .append("sessionSigningSecret", "synthetic-secret");
    }

    private static Document draft() {
        return new Document("_id", WORKFLOW).append("organizationId", ORG).append("draftVersion", 7)
                .append("status", "PUBLISHED").append("publishedVersion", 2).append("name", "form")
                .append("trigger", new Document("type", "FORM").append("form",
                        new Document("active", true).append("slug", "intake")))
                .append("tasks", List.of(new Document("taskId", "t1")))
                .append("unrelatedMetadata", "synthetic-secret");
    }
}
