package com.app.api.service;

import com.app.api.context.AuthContext;
import com.app.api.context.OrganizationContext;
import com.app.api.dto.HumanTaskResponse;
import com.app.api.service.auth.UserAuthService;
import com.app.common.auth.OrganizationRole;
import com.app.common.constant.TaskExecutionStatus;
import com.app.common.constant.WorkflowExecutionStatus;
import com.app.common.entity.WorkflowExecution;
import com.app.common.entity.WorkflowTaskExecution;
import com.app.common.exception.AccessDeniedException;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.exception.UnauthorizedException;
import com.app.common.exception.ValidationException;
import com.app.common.model.task.HumanTaskAction;
import com.app.common.model.task.HumanTaskOutcome;
import com.app.common.model.task.execution.HumanTaskExecutionData;
import com.app.persistence.repository.AuthSessionRepository;
import com.app.persistence.repository.OrganizationMembershipRepository;
import com.app.persistence.repository.WorkflowTaskExecutionRepository;

import lombok.RequiredArgsConstructor;
import org.bson.types.ObjectId;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.HashSet;

/**
 * Action-only human response boundary. No client-supplied responder, arbitrary form
 * payload, platform operator fallback, or access to unrelated task records.
 * The existing task write and root continuation remain separate legacy operations.
 */
@Service
@RequiredArgsConstructor
public class HumanTaskResponseService {

    private final WorkflowTaskExecutionRepository taskExecutionRepository;
    private final AuthSessionRepository sessions;
    private final UserAuthService users;
    private final OrganizationMembershipRepository memberships;

    static final class VerifiedActor {
        private final ObjectId id;
        private final String organization;
        private VerifiedActor(ObjectId id, String organization) {
            this.id = id;
            this.organization = organization;
        }
    }

    /** Verify current exact session and explicit member role before any resource lookup. */
    VerifiedActor requireActor(String organization) {
        ObjectId actor = AuthContext.currentUserIdOrNull();
        String sessionId = AuthContext.getSessionId();
        if (actor == null || sessionId == null || !sessionId.matches("[0-9a-f]{64}")
                || organization == null || !organization.equals(OrganizationContext.getOrganizationId())) {
            throw new UnauthorizedException("Sign in required.");
        }
        var session = sessions.findById(sessionId).orElseThrow(() -> new UnauthorizedException("Sign in required."));
        if (!actor.equals(session.getUserId()) || !sessionId.equals(session.getId())
                || !organization.equals(session.getActiveOrganizationId())
                || session.getExpiresAt() == null || !session.getExpiresAt().isAfter(Instant.now())) {
            throw new UnauthorizedException("Sign in required.");
        }
        // The raw row is not proof of sign-in. Verify current configured mode,
        // signed OIDC protocol/grant epoch (or explicitly configured DEMO grant),
        // and current account authority before reading membership or task data.
        users.requireUser(session);
        var member = memberships.findByUserIdAndOrganizationId(actor, organization)
                .orElseThrow(() -> new AccessDeniedException("Human approval access denied."));
        if (!actor.equals(member.getUserId()) || !organization.equals(member.getOrganizationId())
                || (member.getRole() != OrganizationRole.MEMBER && member.getRole() != OrganizationRole.ORGANIZATION_ADMIN)) {
            throw new AccessDeniedException("Human approval access denied.");
        }
        return new VerifiedActor(actor, organization);
    }

    WorkflowTaskExecution recordResponse(VerifiedActor actor, WorkflowExecution execution,
                                         String taskExecutionId, HumanTaskResponse response) {
        if (actor == null || !actor.id.equals(AuthContext.currentUserIdOrNull())
                || !actor.organization.equals(OrganizationContext.getOrganizationId())
                || execution == null || !actor.organization.equals(execution.getOrganizationId())) {
            throw new AccessDeniedException("Human approval access denied.");
        }
        if (response == null || response.getActionId() == null
                || !response.getActionId().matches("[A-Za-z0-9_-]{1,128}")) {
            throw new ValidationException("Invalid human approval action.");
        }
        if (response.getFormData() != null && !response.getFormData().isEmpty()) {
            throw new ValidationException("Human approval extra fields are unavailable.");
        }
        if (execution.getStatus() != WorkflowExecutionStatus.PAUSED || !opaque(execution.getId())
                || !opaque(execution.getWorkflowDefinitionId()) || !opaque(execution.getCurrentTaskId())
                || !opaque(taskExecutionId)) {
            throw new ValidationException("Human approval is not pending.");
        }
        var task = taskExecutionRepository.findById(taskExecutionId)
                .orElseThrow(() -> new ResourceNotFoundException("WorkflowTaskExecution", taskExecutionId));
        if (!taskExecutionId.equals(task.getId()) || !execution.getId().equals(task.getWorkflowExecutionId())
                || !execution.getWorkflowDefinitionId().equals(task.getWorkflowDefinitionId())
                || !execution.getCurrentTaskId().equals(task.getTaskDefinitionId())) {
            throw new ResourceNotFoundException("WorkflowTaskExecution", taskExecutionId);
        }
        if (!"HUMAN_TASK".equals(task.getTaskType()) || task.getStatus() != TaskExecutionStatus.PAUSED
                || !(task.getExecutionData() instanceof HumanTaskExecutionData data)) {
            throw new ValidationException("Human approval is not pending.");
        }
        // Historical/unclassified pauses cannot be silently interpreted as action-only.
        if (!Integer.valueOf(1).equals(data.getResponsePolicyVersion())
                || data.getFormData() != null && !data.getFormData().isEmpty()
                || data.getCurrentOutcome() != null && data.getCurrentOutcome() != HumanTaskOutcome.PENDING) {
            throw new ValidationException("Human approval response policy is unavailable.");
        }
        String actorId = actor.id.toHexString();
        if (data.getAssignee() != null && !actorId.equals(data.getAssignee())) {
            throw new AccessDeniedException("Human approval access denied.");
        }
        var ids = new HashSet<String>();
        if (data.getAvailableActions() == null || data.getAvailableActions().isEmpty()
                || data.getAvailableActions().size() > 50 || data.getAvailableActions().stream().anyMatch(action ->
                    action == null || action.getId() == null || !action.getId().matches("[A-Za-z0-9_-]{1,128}")
                            || action.getOutcome() == null || !ids.add(action.getId()))) {
            throw new ValidationException("Human approval action configuration is invalid.");
        }
        HumanTaskAction action = data.getAvailableActions().stream()
                .filter(candidate -> candidate.getId().equals(response.getActionId())).findFirst()
                .orElseThrow(() -> new ValidationException("Invalid human approval action."));

        Instant now = Instant.now();
        data.setActionTaken(action.getId());
        data.setCurrentOutcome(action.getOutcome());
        data.setRespondedBy(actorId);
        data.setRespondedAt(now);
        task.setStatus(mapOutcomeToStatus(action.getOutcome()));
        if (action.getOutcome() != HumanTaskOutcome.PENDING) task.setEndTime(now);
        task.setExecutionData(data);
        return taskExecutionRepository.save(task);
    }

    private static boolean opaque(String value) {
        return value != null && value.matches("[A-Za-z0-9_-]{1,128}");
    }

    public boolean isTerminalOutcome(WorkflowTaskExecution taskExecution) {
        if (!(taskExecution.getExecutionData() instanceof HumanTaskExecutionData data)) return false;
        HumanTaskOutcome outcome = data.getCurrentOutcome();
        return outcome == HumanTaskOutcome.APPROVED || outcome == HumanTaskOutcome.REJECTED;
    }

    private TaskExecutionStatus mapOutcomeToStatus(HumanTaskOutcome outcome) {
        return switch (outcome) {
            case APPROVED -> TaskExecutionStatus.COMPLETED;
            case REJECTED -> TaskExecutionStatus.FAILED;
            case PENDING -> TaskExecutionStatus.PAUSED;
        };
    }
}
