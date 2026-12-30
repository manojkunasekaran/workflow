package com.app.persistence.config;

import com.app.common.constant.CollectionNames;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.index.IndexOperations;

@Slf4j
@Configuration
@RequiredArgsConstructor
@ConditionalOnProperty(
        name = "workflow.persistence.indexes.ensure-on-startup",
        havingValue = "true",
        matchIfMissing = true
)
public class PersistenceIndexConfiguration {

    private final ObjectProvider<MongoTemplate> mongoTemplateProvider;

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        ensureIndexes();
    }

    public void ensureIndexes() {
        MongoTemplate mongoTemplate = mongoTemplateProvider.getIfAvailable();
        if (mongoTemplate == null) {
            log.debug("MongoTemplate not available; skipping programmatic MongoDB index setup");
            return;
        }

        try {
            IndexOperations versionIndexOps = mongoTemplate.indexOps(CollectionNames.WORKFLOW_VERSIONS);
            versionIndexOps.ensureIndex(new Index()
                    .on("organizationId", Sort.Direction.ASC)
                    .on("workflowDefinitionId", Sort.Direction.ASC)
                    .on("version", Sort.Direction.ASC)
                    .unique()
                    .named("org_workflow_version_unique"));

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
            log.warn("Unable to ensure MongoDB indexes on startup: {}", ex.getMessage());
        }
    }
}
