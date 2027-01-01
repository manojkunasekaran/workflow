package com.app.persistence.repository;

import com.app.common.entity.ConnectionStatus;
import com.app.common.entity.IntegrationCredential;
import lombok.RequiredArgsConstructor;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Repository;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Compare and set only the authorized row and explicitly permitted fields. Never upserts. */
@Repository
@RequiredArgsConstructor
public class CredentialMutationStore {

    private final MongoOperations mongo;

    public Optional<IntegrationCredential> edit(IntegrationCredential expected, String name,
                                                 Map<String, String> encrypted, boolean credentialsChanged,
                                                 String actor) {
        Update patch = new Update().set("name", name);
        if (credentialsChanged) {
            patch.set("credentials", encrypted)
                    .set("connectionStatus", ConnectionStatus.UNKNOWN)
                    .unset("connectedAs")
                    .unset("lastUsedAt");
        }
        return compareAndSet(expected, patch.set("lastModifiedBy", actor));
    }

    public Optional<IntegrationCredential> verify(IntegrationCredential expected, ConnectionStatus status,
                                                   String connectedAs, String actor) {
        Update patch = new Update().set("connectionStatus", status).set("lastModifiedBy", actor);
        if (connectedAs == null) patch.unset("connectedAs");
        else patch.set("connectedAs", connectedAs);
        return compareAndSet(expected, patch);
    }

    public boolean delete(IntegrationCredential expected) {
        return mongo.remove(observedRow(expected), IntegrationCredential.class).getDeletedCount() == 1L;
    }

    private Optional<IntegrationCredential> compareAndSet(IntegrationCredential expected, Update patch) {
        patch.set("writeRevision", UUID.randomUUID().toString()).currentDate("updatedAt");
        return Optional.ofNullable(mongo.findAndModify(observedRow(expected), patch,
                FindAndModifyOptions.options().upsert(false).returnNew(true), IntegrationCredential.class));
    }

    private static Query observedRow(IntegrationCredential expected) {
        // A missing revision is a legacy baseline, not a wildcard. The first coordinated
        // mutation stamps it; other outstanding mutations against that baseline miss.
        return Query.query(Criteria.where("_id").is(expected.getId())
                .and("organizationId").is(expected.getOrganizationId())
                .and("credentialScope").is(expected.getCredentialScope())
                .and("userId").is(expected.getUserId())
                .and("connectorId").is(expected.getConnectorId())
                .and("type").is(expected.getType())
                .and("tokenType").is(expected.getTokenType())
                .and("writeRevision").is(expected.getWriteRevision()));
    }
}
