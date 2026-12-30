package com.app.persistence.config;

import com.app.common.constant.CollectionNames;
import com.app.persistence.config.properties.WorkflowPersistenceProperties;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.IndexDefinition;
import org.springframework.data.mongodb.core.index.IndexField;
import org.springframework.data.mongodb.core.index.IndexInfo;
import org.springframework.data.mongodb.core.index.IndexOperations;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PersistenceIndexConfigurationTest {

    @Mock
    private ObjectProvider<MongoTemplate> mongoTemplateProvider;

    @Mock
    private MongoTemplate mongoTemplate;

    @Mock
    private IndexOperations versionIndexOps;

    @Mock
    private IndexOperations auditIndexOps;

    @Mock
    private IndexOperations mcpIndexOps;

    private final WorkflowPersistenceProperties properties = new WorkflowPersistenceProperties();

    @Test
    void ensureIndexes_failsClosedWhenMongoTemplateUnavailable() {
        when(mongoTemplateProvider.getIfAvailable()).thenReturn(null);
        PersistenceIndexConfiguration config = new PersistenceIndexConfiguration(mongoTemplateProvider, properties);

        assertThatThrownBy(config::onApplicationReady)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("required workflow version index");
        verifyNoInteractions(mongoTemplate);
    }

    @Test
    void ensureIndexes_propagatesCriticalDatabaseFailure() {
        when(mongoTemplateProvider.getIfAvailable()).thenReturn(mongoTemplate);
        when(mongoTemplate.indexOps(CollectionNames.WORKFLOW_VERSIONS))
                .thenThrow(new RuntimeException("Mongo unavailable"));
        PersistenceIndexConfiguration config = new PersistenceIndexConfiguration(mongoTemplateProvider, properties);

        assertThatThrownBy(config::ensureIndexes).hasMessageContaining("Mongo unavailable");
        verifyNoInteractions(auditIndexOps, mcpIndexOps);
    }

    @Test
    void ensureIndexes_propagatesUniqueIndexCreationConflictWithoutDeletingData() {
        when(mongoTemplateProvider.getIfAvailable()).thenReturn(mongoTemplate);
        when(mongoTemplate.indexOps(CollectionNames.WORKFLOW_VERSIONS)).thenReturn(versionIndexOps);
        when(versionIndexOps.ensureIndex(any(IndexDefinition.class)))
                .thenThrow(new RuntimeException("Duplicate key/index conflict"));
        PersistenceIndexConfiguration config = new PersistenceIndexConfiguration(mongoTemplateProvider, properties);

        assertThatThrownBy(config::ensureIndexes).hasMessageContaining("Duplicate key/index conflict");
        verify(versionIndexOps, never()).dropAllIndexes();
        verify(versionIndexOps, never()).dropIndex(any());
        verifyNoInteractions(auditIndexOps, mcpIndexOps);
    }

    @Test
    void ensureIndexes_optionalSecondaryIndexFailureRemainsBestEffort() {
        when(mongoTemplateProvider.getIfAvailable()).thenReturn(mongoTemplate);
        when(mongoTemplate.indexOps(CollectionNames.WORKFLOW_VERSIONS)).thenReturn(versionIndexOps);
        when(versionIndexOps.getIndexInfo()).thenReturn(List.of(validVersionIndex()));
        when(mongoTemplate.indexOps(CollectionNames.WORKFLOW_AUDIT_LOGS))
                .thenThrow(new RuntimeException("Optional index unavailable"));
        PersistenceIndexConfiguration config = new PersistenceIndexConfiguration(mongoTemplateProvider, properties);

        assertThatCode(config::ensureIndexes).doesNotThrowAnyException();
    }

    @Test
    void ensureIndexes_createsAllNamedCompoundAndUniqueIndexes() {
        when(mongoTemplateProvider.getIfAvailable()).thenReturn(mongoTemplate);
        when(mongoTemplate.indexOps(CollectionNames.WORKFLOW_VERSIONS)).thenReturn(versionIndexOps);
        when(versionIndexOps.getIndexInfo()).thenReturn(List.of(validVersionIndex()));
        when(mongoTemplate.indexOps(CollectionNames.WORKFLOW_AUDIT_LOGS)).thenReturn(auditIndexOps);
        when(mongoTemplate.indexOps(CollectionNames.TRIGGER_MCP_LOGS)).thenReturn(mcpIndexOps);

        PersistenceIndexConfiguration config = new PersistenceIndexConfiguration(mongoTemplateProvider, properties);
        config.ensureIndexes();

        ArgumentCaptor<IndexDefinition> versionCaptor = ArgumentCaptor.forClass(IndexDefinition.class);
        verify(versionIndexOps).ensureIndex(versionCaptor.capture());
        assertThat(versionCaptor.getValue().getIndexOptions().getString("name"))
                .isEqualTo("org_workflow_version_unique");
        assertThat(versionCaptor.getValue().getIndexOptions().getBoolean("unique")).isTrue();
        assertThat(versionCaptor.getValue().getIndexKeys().keySet())
                .containsExactly("organizationId", "workflowDefinitionId", "version");

        ArgumentCaptor<IndexDefinition> auditCaptor = ArgumentCaptor.forClass(IndexDefinition.class);
        verify(auditIndexOps, org.mockito.Mockito.times(2)).ensureIndex(auditCaptor.capture());
        List<String> auditIndexNames = auditCaptor.getAllValues().stream()
                .map(def -> def.getIndexOptions().getString("name"))
                .toList();
        assertThat(auditIndexNames).containsExactly("org_workflow_timestamp_idx", "org_timestamp_idx");

        ArgumentCaptor<IndexDefinition> mcpCaptor = ArgumentCaptor.forClass(IndexDefinition.class);
        verify(mcpIndexOps).ensureIndex(mcpCaptor.capture());
        assertThat(mcpCaptor.getValue().getIndexOptions().getString("name"))
                .isEqualTo("org_timestamp_idx");
        assertThat(mcpCaptor.getValue().getIndexKeys().keySet())
                .containsExactly("organizationId", "timestamp");
        verify(versionIndexOps).ensureIndex(any(IndexDefinition.class));
    }

    @Test
    void externallyManagedIndexes_areVerifiedWithoutCreation() {
        properties.getIndexes().setEnsureOnStartup(false);
        when(mongoTemplateProvider.getIfAvailable()).thenReturn(mongoTemplate);
        when(mongoTemplate.indexOps(CollectionNames.WORKFLOW_VERSIONS)).thenReturn(versionIndexOps);
        when(versionIndexOps.getIndexInfo()).thenReturn(List.of(validVersionIndex()));

        new PersistenceIndexConfiguration(mongoTemplateProvider, properties).ensureIndexes();

        verify(versionIndexOps, never()).ensureIndex(any());
        verifyNoInteractions(auditIndexOps, mcpIndexOps);
    }

    @Test
    void externallyManagedIndexMissingIsFatal() {
        properties.getIndexes().setEnsureOnStartup(false);
        when(mongoTemplateProvider.getIfAvailable()).thenReturn(mongoTemplate);
        when(mongoTemplate.indexOps(CollectionNames.WORKFLOW_VERSIONS)).thenReturn(versionIndexOps);
        when(versionIndexOps.getIndexInfo()).thenReturn(List.of());

        assertThatThrownBy(new PersistenceIndexConfiguration(mongoTemplateProvider, properties)::ensureIndexes)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("org_workflow_version_unique");
        verify(versionIndexOps, never()).ensureIndex(any());
    }

    @Test
    void indexVerificationRejectsInvalidOptionsAndFieldsEvenIfNameMatches() {
        properties.getIndexes().setEnsureOnStartup(false);
        when(mongoTemplateProvider.getIfAvailable()).thenReturn(mongoTemplate);
        when(mongoTemplate.indexOps(CollectionNames.WORKFLOW_VERSIONS)).thenReturn(versionIndexOps);
        List<IndexField> fields = validVersionIndex().getIndexFields();
        IndexInfo nonUnique = new IndexInfo(fields, "org_workflow_version_unique", false, false, null);
        IndexInfo sparse = new IndexInfo(fields, "org_workflow_version_unique", true, true, null);
        IndexInfo wrongFields = new IndexInfo(fields.subList(0, 2), "org_workflow_version_unique", true, false, null);
        IndexInfo partial = IndexInfo.indexInfoOf(new Document("name", "org_workflow_version_unique")
                .append("key", new Document("organizationId", 1)
                        .append("workflowDefinitionId", 1).append("version", 1))
                .append("unique", true)
                .append("partialFilterExpression", new Document("version", new Document("$gt", 1))));
        when(versionIndexOps.getIndexInfo()).thenReturn(List.of(nonUnique), List.of(sparse),
                List.of(wrongFields), List.of(partial));
        PersistenceIndexConfiguration config = new PersistenceIndexConfiguration(mongoTemplateProvider, properties);

        for (int i = 0; i < 4; i++) {
            assertThatThrownBy(config::ensureIndexes)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Required unique workflow version index");
        }
        verify(versionIndexOps, never()).ensureIndex(any());
        verifyNoInteractions(auditIndexOps, mcpIndexOps);
    }

    @Test
    void indexCreationMustAlsoBeVerified() {
        when(mongoTemplateProvider.getIfAvailable()).thenReturn(mongoTemplate);
        when(mongoTemplate.indexOps(CollectionNames.WORKFLOW_VERSIONS)).thenReturn(versionIndexOps);
        when(versionIndexOps.getIndexInfo()).thenReturn(List.of());

        assertThatThrownBy(new PersistenceIndexConfiguration(mongoTemplateProvider, properties)::ensureIndexes)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Required unique workflow version index");
        verify(versionIndexOps).ensureIndex(any());
        verifyNoInteractions(auditIndexOps, mcpIndexOps);
    }

    private IndexInfo validVersionIndex() {
        return new IndexInfo(List.of(
                IndexField.create("organizationId", Sort.Direction.ASC),
                IndexField.create("workflowDefinitionId", Sort.Direction.ASC),
                IndexField.create("version", Sort.Direction.ASC)),
                "org_workflow_version_unique", true, false, null);
    }
}
