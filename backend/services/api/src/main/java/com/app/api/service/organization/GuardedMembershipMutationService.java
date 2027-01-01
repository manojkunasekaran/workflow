package com.app.api.service.organization;

import com.app.api.context.AuthContext;
import com.app.api.context.OrganizationContext;
import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.api.policy.edge.OriginCheckFilter;
import com.app.common.auth.OrganizationRole;
import com.app.common.exception.AccessDeniedException;
import com.app.common.exception.ValidationException;
import com.app.persistence.admission.GuardedOrganizationMembershipWriter;
import com.app.persistence.admission.GuardedOrganizationMembershipWriter.Result;
import com.app.persistence.admission.GuardedOrganizationMembershipWriter.Status;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/** Actual guarded route service; existing legacy service still denies all writes in required mode. */
@Service
public class GuardedMembershipMutationService {
    private final WorkflowApiProperties workflow;
    private final WorkflowSecurityProperties security;
    private final ObjectProvider<GuardedOrganizationMembershipWriter> writer;
    private final OriginCheckFilter.TrustedOrigins origins;

    public GuardedMembershipMutationService(WorkflowApiProperties workflow, WorkflowSecurityProperties security,
                                             ObjectProvider<GuardedOrganizationMembershipWriter> writer) {
        this.workflow = workflow;
        this.security = security;
        this.writer = writer;
        this.origins = new OriginCheckFilter.TrustedOrigins(security.getAllowedOrigins());
    }

    public Result changeRole(HttpServletRequest request, String membershipId, OrganizationRole expected,
                             OrganizationRole role) {
        var ready = prepare(request);
        if (ready == null) return new Result(Status.UNAVAILABLE, null);
        if (expected == null || role == null || expected == role)
            throw new ValidationException("Expected current role and a different replacement role are required.");
        return ready.changeRole(AuthContext.currentUserIdOrNull(), OrganizationContext.getOrganizationId(),
                AuthContext.getSessionId(), membershipId, expected, role);
    }

    public Result revoke(HttpServletRequest request, String membershipId, OrganizationRole expected) {
        var ready = prepare(request);
        if (ready == null) return new Result(Status.UNAVAILABLE, null);
        if (expected == null) throw new ValidationException("Expected current role is required.");
        return ready.revoke(AuthContext.currentUserIdOrNull(), OrganizationContext.getOrganizationId(),
                AuthContext.getSessionId(), membershipId, expected);
    }

    private GuardedOrganizationMembershipWriter prepare(HttpServletRequest request) {
        if (workflow.getSourceWriterMode() != WorkflowApiProperties.SourceWriterMode.DURABLE_REQUIRED) return null;
        // Actual resolved MVC operation checks trusted origin even if path normalization
        // would cause the global raw-path filter to miss. No Originless cookie mutation.
        if (!security.isEnabled() || request == null || !origins.allows(request)) {
            throw new AccessDeniedException("Cross-site request rejected.");
        }
        // Nothing can fall through to the old repository service if the bean is absent.
        try { return writer.getIfAvailable(); }
        catch (RuntimeException unavailable) { return null; }
    }
}
