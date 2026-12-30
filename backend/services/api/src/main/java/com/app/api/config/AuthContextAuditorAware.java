package com.app.api.config;

import com.app.api.context.AuthContext;
import org.bson.types.ObjectId;
import org.springframework.data.domain.AuditorAware;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * Spring Data MongoDB {@link AuditorAware} backed by {@link AuthContext}.
 * Returns {@link Optional#empty()} when executed on background/scheduler/migration threads
 * without an authenticated user context.
 */
@Component("authContextAuditorAware")
public class AuthContextAuditorAware implements AuditorAware<String> {

    @Override
    public Optional<String> getCurrentAuditor() {
        return Optional.ofNullable(AuthContext.currentUserIdOrNull())
                .map(ObjectId::toHexString);
    }
}
