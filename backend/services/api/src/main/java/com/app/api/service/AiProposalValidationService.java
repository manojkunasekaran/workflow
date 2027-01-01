package com.app.api.service;

import com.app.api.config.AuthProperties;
import com.app.api.context.AuthContext;
import com.app.api.context.OrganizationContext;
import com.app.common.auth.AuthMode;
import com.app.persistence.admission.AiProposalValidationStore;
import com.mongodb.client.MongoClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.stereotype.Service;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Real request-scoped review validator, never an AI provider or authoring grant. */
@Service
public class AiProposalValidationService {
    private final AuthProperties auth;
    private final ObjectProvider<MongoClient> clients;
    private final ObjectProvider<MongoDatabaseFactory> factories;
    private final AtomicReference<AiProposalValidationStore> store = new AtomicReference<>();
    private final AtomicBoolean initializing = new AtomicBoolean();

    public AiProposalValidationService(AuthProperties auth, ObjectProvider<MongoClient> clients,
                                       ObjectProvider<MongoDatabaseFactory> factories) {
        this.auth = auth;
        this.clients = clients;
        this.factories = factories;
    }

    public AiProposalValidationStore.Result validate(String workflowId, int draftVersion, byte[] supplied) {
        var actor = AuthContext.currentUserIdOrNull();
        String org = OrganizationContext.getOrganizationId(), session = AuthContext.getSessionId();
        if (auth.getMode() != AuthMode.OAUTH || actor == null || AuthContext.isPlatformAdmin()
                || org == null || session == null) return AiProposalValidationStore.Denied.INSTANCE;
        try {
            var current = store.get();
            if (current == null) {
                // Avoid a startup dependency on an unavailable database for unrelated routes.
                // One caller validates the actual Mongo client/factory pairing; others fail closed.
                if (!initializing.compareAndSet(false, true)) return AiProposalValidationStore.Denied.INSTANCE;
                try {
                    current = store.get();
                    if (current == null) {
                        var client = clients.getIfAvailable();
                        var factory = factories.getIfAvailable();
                        if (client == null || factory == null) return AiProposalValidationStore.Denied.INSTANCE;
                        current = new AiProposalValidationStore(client, factory);
                        store.set(current);
                    }
                } finally {
                    initializing.set(false);
                }
            }
            return current.validate(actor, org, session, workflowId, draftVersion, supplied);
        } catch (RuntimeException unavailable) {
            return AiProposalValidationStore.Denied.INSTANCE;
        }
    }
}
