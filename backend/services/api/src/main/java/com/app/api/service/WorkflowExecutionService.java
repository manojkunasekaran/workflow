package com.app.api.service;

import com.app.common.constant.ExecutionProtocol;
import com.app.api.dto.HumanTaskResponse;
import com.app.api.exception.ManualAdmissionUnavailableException;
import com.app.api.exception.RootAdmissionUnavailableException;
import com.app.api.service.organization.OrganizationAccess;
import com.app.api.util.PaginationUtils;
import com.app.common.constant.ExecutionType;
import com.app.common.constant.TaskExecutionStatus;
import com.app.common.constant.WorkflowExecutionStatus;
import com.app.common.entity.WorkflowExecution;
import com.app.common.model.ExecutionListSummary;
import com.app.common.entity.WorkflowTaskExecution;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.exception.ValidationException;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.variable.VariableValue;
import com.app.messaging.dispatch.ExecutionMessageDispatcherRegistry;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowExecutionRepository;
import com.app.persistence.repository.WorkflowTaskExecutionRepository;
import com.app.persistence.repository.WorkflowVersionRepository;

import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import com.app.api.config.properties.WorkflowApiProperties;

@Slf4j
@Service
public class WorkflowExecutionService {

    private static final Set<String> ALLOWED_EXECUTION_SORT_FIELDS = Set.of("startTime");
    private static final long MAX_HISTORY_OFFSET = 100_000L;

    private final WorkflowExecutionRepository executionRepository;
    private final WorkflowDefinitionRepository definitionRepository;
    private final WorkflowTaskExecutionRepository taskExecutionRepository;
    private final WorkflowVersionRepository versionRepository;
    private final ExecutionMessageDispatcherRegistry messageDispatcherRegistry;
    private final ExecutionSyncWaiter syncWaiter;
    private final HumanTaskResponseService humanTaskResponseService;
    private final WorkflowApiProperties properties;
    private final OrganizationAccess organizationAccess;

    public WorkflowExecutionService(
            WorkflowExecutionRepository executionRepository,
            WorkflowDefinitionRepository definitionRepository,
            WorkflowTaskExecutionRepository taskExecutionRepository,
            WorkflowVersionRepository versionRepository,
            ExecutionMessageDispatcherRegistry messageDispatcherRegistry,
            ExecutionSyncWaiter syncWaiter,
            HumanTaskResponseService humanTaskResponseService,
            WorkflowApiProperties properties,
            OrganizationAccess organizationAccess) {
        this.executionRepository = executionRepository;
        this.definitionRepository = definitionRepository;
        this.taskExecutionRepository = taskExecutionRepository;
        this.versionRepository = versionRepository;
        this.messageDispatcherRegistry = messageDispatcherRegistry;
        this.syncWaiter = syncWaiter;
        this.humanTaskResponseService = humanTaskResponseService;
        this.properties = properties;
        this.organizationAccess = organizationAccess;
    }

    /**
     * Check before a caller-initiated legacy execution operation does any work.
     * This is a cutover interlock, not a durable admission implementation.
     * Missing/unknown-in-code mode cannot select the legacy path.
     */
    public void requireLegacyManualIngressAvailable() {
        requireLegacyRootIngressAvailable();
        if (properties.getExecution().getManualAdmissionMode() != WorkflowApiProperties.ManualAdmissionMode.LEGACY) {
            throw new ManualAdmissionUnavailableException();
        }
    }

    /** Global API cutover safety check. This is not a durable admission implementation. */
    public void requireLegacyRootIngressAvailable() {
        if (!properties.getExecution().legacyRootIngressAvailable()) {
            throw new RootAdmissionUnavailableException();
        }
    }

    private void guardLegacyManualSource(TriggerType triggeredBy) {
        requireLegacyRootIngressAvailable();
        // A null source is persisted as MANUAL by createQueuedExecution.
        if (triggeredBy == null || triggeredBy == TriggerType.MANUAL) {
            requireLegacyManualIngressAvailable();
        }
    }

    /**
     * Trigger a workflow execution.
     * Overload for backward compatibility — defaults triggeredBy to MANUAL.
     */
    public WorkflowExecution triggerExecution(
            String definitionId, Map<String, VariableValue> inputs, ExecutionType executionType) {
        return triggerExecution(definitionId, inputs, executionType, TriggerType.MANUAL, null);
    }

    public WorkflowExecution triggerExecutionForOrganization(
            String definitionId,
            String organizationId,
            Map<String, VariableValue> inputs,
            ExecutionType executionType,
            TriggerType triggeredBy) {
        return triggerExecutionForOrganization(
                definitionId, organizationId, inputs, executionType, triggeredBy, null);
    }

    public WorkflowExecution triggerExecutionForOrganization(
            String definitionId,
            String organizationId,
            Map<String, VariableValue> inputs,
            ExecutionType executionType,
            TriggerType triggeredBy,
            Integer workflowVersion) {
        guardLegacyManualSource(triggeredBy);
        var definition = definitionRepository.findByIdAndOrganizationId(definitionId, organizationId)
                .orElseThrow(() -> new ResourceNotFoundException("WorkflowDefinition", definitionId));
        assertVersionExistsIfPinned(organizationId, definitionId, workflowVersion);

        WorkflowExecution execution = createQueuedExecution(
                definition, executionType, inputs, triggeredBy, workflowVersion);
        messageDispatcherRegistry.dispatch(executionType, execution.getId());
        return execution;
    }

    public void resumeAfterFormStep(String executionId, String taskExecutionId) {
        String organizationId = organizationAccess.requireOrganizationId();
        WorkflowExecution execution = executionRepository.findLegacyByIdAndOrganizationId(executionId, organizationId)
                .orElseThrow(() -> new ResourceNotFoundException("WorkflowExecution", executionId));
        organizationAccess.assertSameOrganization(execution.getOrganizationId());
        assertPaused(execution);
        WorkflowTaskExecution taskExecution = requireCurrentTask(execution, executionId, taskExecutionId);

        if (!"FORM".equals(taskExecution.getTaskType())) {
            throw new ValidationException("Task is not a FORM");
        }
        if (!TaskExecutionStatus.COMPLETED.equals(taskExecution.getStatus())) {
            throw new ValidationException("Form step has not been submitted");
        }

        queueLegacyContinuation(execution);
        messageDispatcherRegistry.dispatch(execution.getExecutionType(), executionId);
    }

    /**
     * Trigger a workflow execution with an explicit trigger source.
     * This is the single entry-point used by the API controller, webhook controller,
     * and scheduler service — no duplicate trigger logic.
     */
    public WorkflowExecution triggerExecution(
            String definitionId, Map<String, VariableValue> inputs,
            ExecutionType executionType, TriggerType triggeredBy) {
        return triggerExecution(definitionId, inputs, executionType, triggeredBy, null);
    }

    public WorkflowExecution triggerExecution(
            String definitionId,
            Map<String, VariableValue> inputs,
            ExecutionType executionType,
            TriggerType triggeredBy,
            Integer workflowVersion) {
        // This overload derives the organization from the current caller.
        // A supplied trigger label is not a way around the manual interlock.
        requireLegacyManualIngressAvailable();
        String organizationId = organizationAccess.requireOrganizationId();
        var definition = definitionRepository.findByIdAndOrganizationId(definitionId, organizationId)
                .orElseThrow(() -> new ResourceNotFoundException("WorkflowDefinition", definitionId));
        assertVersionExistsIfPinned(organizationId, definitionId, workflowVersion);

        WorkflowExecution execution = createQueuedExecution(
                definition, executionType, inputs, triggeredBy, workflowVersion);
        String executionId = execution.getId();

        if (executionType == ExecutionType.SYNC) {
            return awaitSyncExecution(executionId, properties.getExecution().getSyncTimeoutSeconds());
        }

        messageDispatcherRegistry.dispatch(executionType, executionId);
        return execution;
    }

    public WorkflowExecution triggerSyncExecutionWithTimeout(
            String definitionId,
            Map<String, VariableValue> inputs,
            TriggerType triggeredBy,
            long timeoutSeconds) {
        requireLegacyManualIngressAvailable();
        return triggerSyncExecutionWithTimeoutForOrganization(
                definitionId, organizationAccess.requireOrganizationId(), inputs, triggeredBy, timeoutSeconds, null);
    }

    public WorkflowExecution triggerSyncExecutionWithTimeoutForOrganization(
            String definitionId,
            String organizationId,
            Map<String, VariableValue> inputs,
            TriggerType triggeredBy,
            long timeoutSeconds,
            Integer workflowVersion) {
        guardLegacyManualSource(triggeredBy);
        var definition = definitionRepository.findByIdAndOrganizationId(definitionId, organizationId)
                .orElseThrow(() -> new ResourceNotFoundException("WorkflowDefinition", definitionId));
        assertVersionExistsIfPinned(organizationId, definitionId, workflowVersion);

        WorkflowExecution execution = createQueuedExecution(
                definition, ExecutionType.SYNC, inputs, triggeredBy, workflowVersion);
        return awaitSyncExecution(execution.getId(), timeoutSeconds);
    }

    private void assertVersionExistsIfPinned(String organizationId, String definitionId, Integer workflowVersion) {
        if (workflowVersion == null) {
            return;
        }
        versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion(
                        organizationId, definitionId, workflowVersion)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "WorkflowVersion", definitionId + "@v" + workflowVersion));
    }

    private WorkflowExecution awaitSyncExecution(String executionId, long timeoutSeconds) {
        ExecutionSyncWaiter.WaitSession waitSession = syncWaiter.beginWait(executionId);
        messageDispatcherRegistry.dispatch(ExecutionType.SYNC, executionId);
        return syncWaiter.await(waitSession, timeoutSeconds, TimeUnit.SECONDS);
    }

    public WorkflowExecution triggerTestExecution(String definitionId, String targetTaskId, Map<String, Object> cachedSampleData) {
        requireLegacyManualIngressAvailable();
        WorkflowExecution execution = new WorkflowExecution();
        execution.setExecutionProtocol(ExecutionProtocol.LEGACY_V1);
        execution.setWorkflowId(definitionId);
        execution.setWorkflowDefinitionId(definitionId);
        execution.setOrganizationId(organizationAccess.requireOrganizationId());
        execution.setExecutionType(ExecutionType.SYNC);
        execution.setTargetTaskId(targetTaskId);
        execution.setTriggeredBy(TriggerType.MANUAL);
        execution.setStatus(WorkflowExecutionStatus.QUEUED);
        execution.setStartTime(Instant.now());
        execution.setTaskExecutionSummaries(java.util.Collections.synchronizedList(new ArrayList<>()));

        if (cachedSampleData != null) {
            execution.setTaskOutputs(new java.util.concurrent.ConcurrentHashMap<>(cachedSampleData));
        }

        execution = executionRepository.save(execution);
        String executionId = execution.getId();

        ExecutionSyncWaiter.WaitSession waitSession = syncWaiter.beginWait(executionId);
        messageDispatcherRegistry.dispatch(ExecutionType.SYNC, executionId);
        return syncWaiter.await(waitSession, properties.getExecution().getSyncTimeoutSeconds(), TimeUnit.SECONDS);
    }

    private WorkflowExecution createQueuedExecution(
            com.app.common.entity.WorkflowDefinition definition,
            ExecutionType executionType,
            Map<String, VariableValue> inputs,
            TriggerType triggeredBy,
            Integer workflowVersion) {
        String definitionId = definition.getId();
        WorkflowExecution execution = new WorkflowExecution();
        execution.setExecutionProtocol(ExecutionProtocol.LEGACY_V1);
        execution.setWorkflowId(definitionId);
        execution.setWorkflowDefinitionId(definitionId);
        execution.setOrganizationId(definition.getOrganizationId());
        execution.setWorkflowVersion(workflowVersion);
        execution.setExecutionType(executionType);
        execution.setTriggeredBy(triggeredBy != null ? triggeredBy : TriggerType.MANUAL);
        execution.setStatus(WorkflowExecutionStatus.QUEUED);
        execution.setStartTime(Instant.now());
        execution.setTaskExecutionSummaries(Collections.synchronizedList(new ArrayList<>()));

        if (inputs != null) {
            execution.setTriggerInputs(inputs);
        }

        return executionRepository.save(execution);
    }

    public Page<ExecutionListSummary> getAllExecutions(Pageable pageable) {
        // Authorize before the data query; no client-selected organization.
        String organization = organizationAccess.requireOrganizationId();
        Pageable clamped = PaginationUtils.clamp(
                pageable, ALLOWED_EXECUTION_SORT_FIELDS, Sort.by(Sort.Direction.DESC, "startTime"));
        if (clamped.getOffset() > MAX_HISTORY_OFFSET || clamped.getSort().stream().count() != 1) {
            throw new ValidationException("Unsupported execution history pagination");
        }
        Sort.Direction direction = clamped.getSort().getOrderFor("startTime").getDirection();
        Pageable stable = PageRequest.of(clamped.getPageNumber(), clamped.getPageSize(),
                Sort.by(direction, "startTime", "_id"));
        return executionRepository.findHistorySummaries(organization, stable);
    }

    public WorkflowExecution getExecutionById(String id) {
        return executionRepository.findByIdAndOrganizationId(id, organizationAccess.requireOrganizationId())
                .orElseThrow(() -> new ResourceNotFoundException("WorkflowExecution", id));
    }

    public List<WorkflowTaskExecution> getTaskExecutions(String id) {
        getExecutionById(id);
        return taskExecutionRepository.findAllByWorkflowExecutionId(id);
    }

    public WorkflowTaskExecution respondToHumanTask(String executionId, String taskExecutionId,
                                                    HumanTaskResponse response) {
        String organization = organizationAccess.requireOrganizationId();
        var actor = humanTaskResponseService.requireActor(organization);
        WorkflowExecution execution = executionRepository.findLegacyByIdAndOrganizationId(executionId, organization)
                .orElseThrow(() -> new ResourceNotFoundException("WorkflowExecution", executionId));
        if (!executionId.equals(execution.getId()) || !organization.equals(execution.getOrganizationId())) {
            throw new ResourceNotFoundException("WorkflowExecution", executionId);
        }
        assertPaused(execution);
        WorkflowTaskExecution taskExecution = humanTaskResponseService.recordResponse(actor, execution, taskExecutionId, response);

        if (!humanTaskResponseService.isTerminalOutcome(taskExecution)) {
            return taskExecution;
        }

        // The legacy response write and root transition remain separate; a
        // generation-aware transactional continuation is needed for concurrent resumes.
        assertCurrentTask(execution, executionId, taskExecutionId, taskExecution);

        queueLegacyContinuation(execution);

        messageDispatcherRegistry.dispatch(execution.getExecutionType(), executionId);

        log.info("Human task response dispatched");

        return taskExecution; // recorded response, not a post-dispatch mutable task reload
    }

    private void queueLegacyContinuation(WorkflowExecution execution) {
        if (executionRepository.queueLegacyContinuation(execution.getId(), execution.getOrganizationId(),
                execution.getCurrentTaskId()) != 1) {
            throw new ValidationException("Execution is no longer waiting for this step");
        }
        execution.setStatus(WorkflowExecutionStatus.QUEUED);
        execution.setEndTime(null);
    }

    private static void assertPaused(WorkflowExecution execution) {
        if (!WorkflowExecutionStatus.PAUSED.equals(execution.getStatus())) {
            throw new ValidationException(
                    "Execution is not PAUSED, current: " + execution.getStatus());
        }
    }

    private WorkflowTaskExecution requireCurrentTask(
            WorkflowExecution execution, String executionId, String taskExecutionId) {
        WorkflowTaskExecution taskExecution = taskExecutionRepository.findById(taskExecutionId)
                .orElseThrow(() -> new ResourceNotFoundException("WorkflowTaskExecution", taskExecutionId));
        assertCurrentTask(execution, executionId, taskExecutionId, taskExecution);
        return taskExecution;
    }

    private static void assertCurrentTask(WorkflowExecution execution, String executionId,
                                          String taskExecutionId, WorkflowTaskExecution taskExecution) {
        if (!executionId.equals(taskExecution.getWorkflowExecutionId())) {
            // Hide a task belonging to any other root, including another organization.
            throw new ResourceNotFoundException("WorkflowTaskExecution", taskExecutionId);
        }
        if (execution.getCurrentTaskId() == null
                || !execution.getCurrentTaskId().equals(taskExecution.getTaskDefinitionId())) {
            throw new ValidationException("Task does not match the execution's current task");
        }
    }
}
