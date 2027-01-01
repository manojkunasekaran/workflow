package com.app.persistence.repository;

import com.app.common.entity.WorkflowAuditLog;
import com.app.common.enums.WorkflowAuditAction;
import com.mongodb.MongoClientSettings;
import org.bson.Document;
import org.bson.codecs.DocumentCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WorkflowAuditLogRepositoryImplTest {

    @Mock
    private MongoTemplate mongoTemplate;

    @Test
    void searchByOrganizationId_failsClosedWhenOrgIdMissingOrBlank() {
        WorkflowAuditLogRepositoryImpl repository = new WorkflowAuditLogRepositoryImpl(mongoTemplate);

        assertThatThrownBy(() -> repository.searchByOrganizationId(
                null, null, null, null, null, null, PageRequest.of(0, 20)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("organizationId");

        assertThatThrownBy(() -> repository.searchByOrganizationId(
                "   ", "wf-1", WorkflowAuditAction.PUBLISHED, null, null, null, PageRequest.of(0, 20)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("organizationId");

        verifyNoInteractions(mongoTemplate);
    }

    @Test
    void searchByOrganizationId_appliesOrgScopeEscapedActorRegexAndTimestampBounds() {
        WorkflowAuditLogRepositoryImpl repository = new WorkflowAuditLogRepositoryImpl(mongoTemplate);
        Instant from = Instant.parse("2026-12-01T00:00:00Z");
        Instant to = Instant.parse("2026-12-24T23:59:59Z");

        WorkflowAuditLog logEntry = WorkflowAuditLog.builder()
                .id("audit-1")
                .organizationId("org-1")
                .workflowDefinitionId("wf-1")
                .action(WorkflowAuditAction.PUBLISHED)
                .actorEmail("user+test@example.com")
                .timestamp(Instant.parse("2026-12-20T12:00:00Z"))
                .build();

        when(mongoTemplate.find(any(Query.class), eq(WorkflowAuditLog.class))).thenReturn(List.of(logEntry));
        when(mongoTemplate.count(any(Query.class), eq(WorkflowAuditLog.class))).thenReturn(25L);

        Page<WorkflowAuditLog> page = repository.searchByOrganizationId(
                "org-1",
                "wf-1",
                WorkflowAuditAction.PUBLISHED,
                "user+test@example.*",
                from,
                to,
                PageRequest.of(1, 1));

        assertThat(page.getTotalElements()).isEqualTo(25L);
        assertThat(page.getContent()).containsExactly(logEntry);

        ArgumentCaptor<Query> findCaptor = ArgumentCaptor.forClass(Query.class);
        verify(mongoTemplate).find(findCaptor.capture(), eq(WorkflowAuditLog.class));
        Query capturedQuery = findCaptor.getValue();

        Document queryDoc = capturedQuery.getQueryObject();
        String queryJson = queryDoc.toJson(new DocumentCodec(MongoClientSettings.getDefaultCodecRegistry()));
        assertThat(queryJson).contains("\"organizationId\": \"org-1\"");
        assertThat(queryJson).contains("\"workflowDefinitionId\": \"wf-1\"");
        assertThat(queryJson).contains("\"action\": \"PUBLISHED\"");
        assertThat(queryJson).contains("\"pattern\": \"\\\\Quser+test@example.*\\\\E\"");
        assertThat(queryJson).contains("$gte");
        assertThat(queryJson).contains("$lte");

        @SuppressWarnings("unchecked")
        List<Document> andClauses = queryDoc.getList("$and", Document.class);
        List<Document> timestampClauses = andClauses.stream()
                .filter(doc -> doc.containsKey("timestamp"))
                .map(doc -> doc.get("timestamp", Document.class))
                .toList();
        assertThat(timestampClauses).hasSize(1);
        assertThat(timestampClauses.get(0).get("$gte")).isEqualTo(from);
        assertThat(timestampClauses.get(0).get("$lte")).isEqualTo(to);

        Document sortDoc = capturedQuery.getSortObject();
        assertThat(sortDoc.getInteger("timestamp")).isEqualTo(-1);

        ArgumentCaptor<Query> countCaptor = ArgumentCaptor.forClass(Query.class);
        verify(mongoTemplate).count(countCaptor.capture(), eq(WorkflowAuditLog.class));
        assertThat(countCaptor.getValue().getLimit()).isEqualTo(0);
        assertThat(countCaptor.getValue().getSkip()).isEqualTo(0);
    }

    @Test
    void searchByOrganizationId_respectsExplicitSortAndSingleTimeBound() {
        WorkflowAuditLogRepositoryImpl repository = new WorkflowAuditLogRepositoryImpl(mongoTemplate);
        Instant from = Instant.parse("2026-12-01T00:00:00Z");

        when(mongoTemplate.find(any(Query.class), eq(WorkflowAuditLog.class))).thenReturn(List.of());

        Page<WorkflowAuditLog> page = repository.searchByOrganizationId(
                "org-2",
                null,
                null,
                null,
                from,
                null,
                PageRequest.of(0, 5, Sort.by(Sort.Direction.ASC, "timestamp")));

        assertThat(page.getContent()).isEmpty();
        ArgumentCaptor<Query> findCaptor = ArgumentCaptor.forClass(Query.class);
        verify(mongoTemplate).find(findCaptor.capture(), eq(WorkflowAuditLog.class));
        assertThat(findCaptor.getValue().getSortObject().getInteger("timestamp")).isEqualTo(1);
    }

    @Test
    void searchByOrganizationId_clampsOversizedPageAndDefaultsWhenUnpagedAndIgnoresBlankFilters() {
        WorkflowAuditLogRepositoryImpl repository = new WorkflowAuditLogRepositoryImpl(mongoTemplate);

        when(mongoTemplate.find(any(Query.class), eq(WorkflowAuditLog.class))).thenReturn(List.of());

        Page<WorkflowAuditLog> clamped = repository.searchByOrganizationId(
                " org-3 ",
                "   ",
                null,
                "   ",
                null,
                null,
                PageRequest.of(0, 500));

        assertThat(clamped.getSize()).isEqualTo(100);
        ArgumentCaptor<Query> clampedCaptor = ArgumentCaptor.forClass(Query.class);
        verify(mongoTemplate).find(clampedCaptor.capture(), eq(WorkflowAuditLog.class));
        String clampedJson = clampedCaptor.getValue().getQueryObject().toJson();
        assertThat(clampedJson).contains("\"organizationId\": \"org-3\"");
        assertThat(clampedJson).doesNotContain("workflowDefinitionId");
        assertThat(clampedJson).doesNotContain("actorEmail");
        assertThat(clampedCaptor.getValue().getLimit()).isEqualTo(100);

        Page<WorkflowAuditLog> unpaged = repository.searchByOrganizationId(
                "org-3",
                null,
                null,
                null,
                null,
                null,
                null);
        assertThat(unpaged.getNumber()).isEqualTo(0);
        assertThat(unpaged.getSize()).isEqualTo(20);
        assertThat(unpaged.getSort().getOrderFor("timestamp")).isNotNull();
        assertThat(unpaged.getSort().getOrderFor("timestamp").getDirection()).isEqualTo(Sort.Direction.DESC);
    }
}
