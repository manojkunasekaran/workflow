package com.app.api.audit;

import com.app.api.config.AuthProperties;
import com.app.persistence.admission.CanonicalRequestAuditStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.concurrent.atomic.AtomicReference;

/** Registered on real MVC handlers; session context must have been established by the servlet filter. */
@Configuration
public class SensitiveRequestAuditConfiguration implements WebMvcConfigurer {
    private final SensitiveRequestAuditInterceptor interceptor;
    private final AtomicReference<CanonicalRequestAuditStore> store = new AtomicReference<>();

    public SensitiveRequestAuditConfiguration(ObjectProvider<AuthProperties> auth, ObjectProvider<MongoDatabaseFactory> factory) {
        interceptor = new SensitiveRequestAuditInterceptor(() -> {
            // MVC slices may omit the authentication component. Annotated handlers must
            // still fail closed; unrelated controllers do not require this audit store.
            AuthProperties properties = auth.getIfAvailable();
            return properties == null ? null : properties.getMode();
        }, (route, actor, org, sessionDigest) -> {
            // Resolve only when needed; no automatic DDL/startup dependency for unrelated routes.
            // One stable store/cache per API application, not one cache per HTTP request.
            CanonicalRequestAuditStore current = store.get();
            if (current == null) {
                var database = factory.getIfAvailable();
                if (database == null) return CanonicalRequestAuditStore.Result.UNAVAILABLE;
                var candidate = new CanonicalRequestAuditStore(database);
                current = store.compareAndSet(null, candidate) ? candidate : store.get();
            }
            return current.record(route, actor, org, sessionDigest);
        });
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(interceptor);
    }
}
