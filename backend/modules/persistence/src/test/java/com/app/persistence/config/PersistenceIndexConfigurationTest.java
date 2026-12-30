package com.app.persistence.config;

import com.app.common.constant.CollectionNames;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.IndexDefinition;
import org.springframework.data.mongodb.core.index.IndexOperations;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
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

    @Test
    void ensureIndexes_skipsSafelyWhenMongoTemplateUnavailable() {
        when(mongoTemplateProvider.getIfAvailable()).thenReturn(null);
        PersistenceIndexConfiguration config = new PersistenceIndexConfiguration(mongoTemplateProvider);

        assertThatCode(config::onApplicationReady).doesNotThrowAnyException();
        verifyNoInteractions(mongoTemplate);
    }

    @Test
    void ensureIndexes_catchesMongoExceptionsWithoutCrashingStartup() {
        when(mongoTemplateProvider.getIfAvailable()).thenReturn(mongoTemplate);
        when(mongoTemplate.indexOps(CollectionNames.WORKFLOW_VERSIONS))
                .thenThrow(new RuntimeException("Mongo unavailable"));
        PersistenceIndexConfiguration config = new PersistenceIndexConfiguration(mongoTemplateProvider);

        assertThatCode(config::ensureIndexes).doesNotThrowAnyException();
    }

    @Test
    void ensureIndexes_createsAllNamedCompoundAndUniqueIndexes() {
        when(mongoTemplateProvider.getIfAvailable()).thenReturn(mongoTemplate);
        when(mongoTemplate.indexOps(CollectionNames.WORKFLOW_VERSIONS)).thenReturn(versionIndexOps);
        when(mongoTemplate.indexOps(CollectionNames.WORKFLOW_AUDIT_LOGS)).thenReturn(auditIndexOps);
        when(mongoTemplate.indexOps(CollectionNames.TRIGGER_MCP_LOGS)).thenReturn(mcpIndexOps);

        PersistenceIndexConfiguration config = new PersistenceIndexConfiguration(mongoTemplateProvider);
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
}
