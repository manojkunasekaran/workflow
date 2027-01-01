package com.app.api.service;

import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.api.context.AuthContext;
import com.app.api.context.OrganizationContext;
import com.app.api.dto.UnpublishWorkflowRequest;
import com.app.api.policy.edge.OriginCheckFilter;
import com.app.common.exception.AccessDeniedException;
import com.app.common.exception.ValidationException;
import com.app.persistence.admission.GuardedManualUnpublishWriter;
import com.app.persistence.admission.GuardedManualUnpublishWriter.Result;
import com.app.persistence.admission.GuardedManualUnpublishWriter.Status;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/** Actual resolved MVC guard; no call to the old workflow/trigger services in required mode. */
@Service
public class GuardedManualUnpublishService {
    private final WorkflowApiProperties workflow;
    private final WorkflowSecurityProperties security;
    private final ObjectProvider<GuardedManualUnpublishWriter> provider;
    private final OriginCheckFilter.TrustedOrigins origins;

    public GuardedManualUnpublishService(WorkflowApiProperties workflow, WorkflowSecurityProperties security,
                                         ObjectProvider<GuardedManualUnpublishWriter> provider) {
        this.workflow = workflow;
        this.security = security;
        this.provider = provider;
        this.origins = new OriginCheckFilter.TrustedOrigins(security.getAllowedOrigins());
    }

    public Result unpublish(HttpServletRequest servletRequest, String workflowId, UnpublishWorkflowRequest request) {
        if (workflow.getSourceWriterMode() != WorkflowApiProperties.SourceWriterMode.DURABLE_REQUIRED
                || workflow.getExecution().getRootAdmissionMode() != WorkflowApiProperties.RootAdmissionMode.DURABLE_REQUIRED
                || workflow.getExecution().getManualAdmissionMode() != WorkflowApiProperties.ManualAdmissionMode.DURABLE_REQUIRED)
            return unavailable();
        if (!security.isEnabled() || servletRequest == null || !origins.allows(servletRequest))
            throw new AccessDeniedException("Cross-site request rejected.");
        final GuardedManualUnpublishWriter writer;
        try { writer = provider.getIfAvailable(); }
        catch (RuntimeException unavailable) { return unavailable(); }
        if (writer == null) return unavailable();
        if (request == null || request.getExpectedDraftVersion() == null || request.getExpectedDraftVersion() < 1
                || request.getExpectedPublishedVersion() == null || request.getExpectedPublishedVersion() < 1
                || request.getExpectedUpdatedAt() == null || request.getExpectedUpdatedAt().getNano() % 1_000_000 != 0)
            throw new ValidationException("Current draft and published revisions and update time are required.");
        if (request.getNote() != null && !request.getNote().isBlank())
            throw new ValidationException("Guarded manual unpublish does not store free-text notes. Leave note empty.");
        return writer.unpublish(AuthContext.currentUserIdOrNull(), OrganizationContext.getOrganizationId(),
                AuthContext.getSessionId(), workflowId, request.getExpectedDraftVersion(), request.getExpectedPublishedVersion(),
                request.getExpectedUpdatedAt());
    }

    private static Result unavailable() { return new Result(Status.UNAVAILABLE, null, null, null, null); }
}
