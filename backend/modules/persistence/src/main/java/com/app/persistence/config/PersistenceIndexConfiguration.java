package com.app.persistence.config;

import com.app.common.constant.CollectionNames;
import com.app.persistence.config.properties.WorkflowPersistenceProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.index.IndexField;
import org.springframework.data.mongodb.core.index.IndexInfo;
import org.springframework.data.mongodb.core.index.IndexOperations;

import java.util.List;

@Slf4j
@Configuration
@RequiredArgsConstructor
public class PersistenceIndexConfiguration {

    private static final String VERSION_INDEX_NAME = "org_workflow_version_unique";
    private static final List<IndexField> VERSION_INDEX_FIELDS = List.of(
            IndexField.create("organizationId", Sort.Direction.ASC),
            IndexField.create("workflowDefinitionId", Sort.Direction.ASC),
            IndexField.create("version", Sort.Direction.ASC));

    private final ObjectProvider<MongoTemplate> mongoTemplateProvider;
    private final WorkflowPersistenceProperties properties;

    @EventListener(ApplicationReadyEvent.class)
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public void onApplicationReady() {
        ensureIndexes();
    }

    public void ensureIndexes() {
        MongoTemplate mongoTemplate = mongoTemplateProvider.getIfAvailable();
        if (mongoTemplate == null) {
            throw new IllegalStateException("MongoTemplate unavailable for required workflow version index");
        }

        // This index protects version identity; legacy publication must not start without it.
        // Keep all critical operations outside the best-effort secondary-index error handler.
        IndexOperations versionIndexOps = mongoTemplate.indexOps(CollectionNames.WORKFLOW_VERSIONS);
        if (properties.getIndexes().isEnsureOnStartup()) {
            versionIndexOps.ensureIndex(new Index()
                    .on("organizationId", Sort.Direction.ASC)
                    .on("workflowDefinitionId", Sort.Direction.ASC)
                    .on("version", Sort.Direction.ASC)
                    .unique()
                    .named(VERSION_INDEX_NAME));
        }
        verifyRequiredVersionIndex(versionIndexOps);

        if (!properties.getIndexes().isEnsureOnStartup()) {
            return; // The database administrator is provisioning the other indexes externally.
        }

        try {
            IndexOperations auditIndexOps = mongoTemplate.indexOps(CollectionNames.WORKFLOW_AUDIT_LOGS);
            auditIndexOps.ensureIndex(new Index()
                    .on("organizationId", Sort.Direction.ASC)
                    .on("workflowDefinitionId", Sort.Direction.ASC)
                    .on("timestamp", Sort.Direction.DESC)
                    .named("org_workflow_timestamp_idx"));
            auditIndexOps.ensureIndex(new Index()
                    .on("organizationId", Sort.Direction.ASC)
                    .on("timestamp", Sort.Direction.DESC)
                    .named("org_timestamp_idx"));

            IndexOperations mcpLogIndexOps = mongoTemplate.indexOps(CollectionNames.TRIGGER_MCP_LOGS);
            mcpLogIndexOps.ensureIndex(new Index()
                    .on("organizationId", Sort.Direction.ASC)
                    .on("timestamp", Sort.Direction.DESC)
                    .named("org_timestamp_idx"));
        } catch (Exception ex) {
            log.warn("Unable to ensure optional MongoDB indexes on startup: {}", ex.getMessage());
        }
    }

    private void verifyRequiredVersionIndex(IndexOperations versionIndexOps) {
        boolean valid = versionIndexOps.getIndexInfo().stream().anyMatch(this::isRequiredVersionIndex);
        if (!valid) {
            throw new IllegalStateException("Required unique workflow version index is missing or invalid: "
                    + VERSION_INDEX_NAME + "; reconcile existing data/indexes before startup");
        }
    }

    private boolean isRequiredVersionIndex(IndexInfo index) {
        return VERSION_INDEX_NAME.equals(index.getName())
                && index.isUnique()
                && !index.isSparse()
                && index.getPartialFilterExpression() == null
                && index.getExpireAfter().isEmpty()
                && VERSION_INDEX_FIELDS.equals(index.getIndexFields());
    }
}
