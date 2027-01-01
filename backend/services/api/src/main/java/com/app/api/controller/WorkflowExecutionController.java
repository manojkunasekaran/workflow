package com.app.api.controller;

import com.app.api.audit.AuditedRequestHandoff;
import com.app.persistence.admission.CanonicalRequestAuditStore.Route;

import com.app.api.dto.HumanTaskResponse;
import com.app.api.dto.HumanTaskResponseReceipt;
import com.app.api.service.ExecutionStreamService;
import com.app.api.service.WorkflowExecutionService;
import com.app.common.constant.ExecutionType;
import com.app.common.entity.WorkflowExecution;
import com.app.common.model.ExecutionListSummary;
import com.app.common.entity.WorkflowTaskExecution;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.model.variable.VariableValue;
import com.app.execution.events.ExecutionEvent;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/executions")
@RequiredArgsConstructor
public class WorkflowExecutionController {

    private final WorkflowExecutionService executionService;
    private final ExecutionStreamService streamService;

    /**
     * Trigger a workflow execution.
     *
     * @param definitionId  the workflow definition ID
     * @param executionType SYNC blocks until complete; ASYNC returns immediately (default)
     * @param payload       optional trigger inputs for variable resolution
     */
    @PostMapping("/{definitionId}")
    public ResponseEntity<WorkflowExecution> trigger(
            @PathVariable String definitionId,
            @RequestParam(required = false, defaultValue = "ASYNC") ExecutionType executionType,
            @RequestBody(required = false) Map<String, VariableValue> payload) {
        WorkflowExecution execution = executionService.triggerExecution(
                definitionId, payload, executionType);
        if (execution.getExecutionType() == ExecutionType.ASYNC) {
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(execution);
        }
        return ResponseEntity.ok(execution);
    }

    /**
     * Get all workflow executions (paginated, most recent first).
     */
    @GetMapping
    @AuditedRequestHandoff(Route.EXECUTION_HISTORY)
    public ResponseEntity<Page<ExecutionListSummary>> getAllExecutions(
            @PageableDefault(sort = "startTime", direction = Sort.Direction.DESC) Pageable pageable) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(executionService.getAllExecutions(pageable));
    }

    /**
     * Get workflow execution by ID.
     */
    @GetMapping("/{id}")
    @AuditedRequestHandoff(Route.EXECUTION_DETAIL)
    public WorkflowExecution getExecutionById(@PathVariable String id) {
        return executionService.getExecutionById(id);
    }

    /**
     * Get all task executions for a workflow execution.
     */
    @GetMapping("/{id}/tasks")
    @AuditedRequestHandoff(Route.EXECUTION_TASKS)
    public List<WorkflowTaskExecution> getTaskExecutions(@PathVariable String id) {
        return executionService.getTaskExecutions(id);
    }

    /**
     * Stream live execution updates (SSE).
     */
    @GetMapping(value = "/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @AuditedRequestHandoff(Route.EXECUTION_STREAM)
    public ResponseEntity<SseEmitter> stream(@PathVariable String id) {
        // Authorize in the tenant-scoped service before installing any listener.
        WorkflowExecution execution;
        try {
            execution = executionService.getExecutionById(id);
        } catch (ResourceNotFoundException ex) {
            // EventSource accepts text/event-stream, not the usual JSON error body.
            // A missing execution and one in another organization are indistinguishable.
            return ResponseEntity.notFound().build();
        }

        SseEmitter emitter = streamService.subscribe(execution.getId());
        // Take a fresh snapshot after subscribing so a transition between the
        // authorization lookup and listener registration is not missed.
        try {
            execution = executionService.getExecutionById(id);
        } catch (ResourceNotFoundException ex) {
            streamService.unsubscribe(emitter);
            return ResponseEntity.notFound().build();
        } catch (RuntimeException ex) {
            streamService.unsubscribe(emitter);
            throw ex;
        }
        if (execution.getStatus() != null) {
            try {
                streamService.sendSnapshot(emitter, ExecutionEvent.of(
                        execution.getId(),
                        execution.getStatus().name(),
                        execution.getCurrentTaskId()));
            } catch (IOException | RuntimeException ex) {
                // The stream service removes the failed subscription and completes it.
                log.debug("Initial execution stream snapshot failed: {}", ex.getClass().getSimpleName());
            }
        }

        return ResponseEntity.ok().body(emitter);
    }

    /**
     * Respond to a pending human task.
     */
    @PostMapping(value = "/{executionId}/tasks/{taskExecutionId}/respond", consumes = MediaType.APPLICATION_JSON_VALUE)
    @AuditedRequestHandoff(Route.HUMAN_TASK_RESPONSE)
    public ResponseEntity<HumanTaskResponseReceipt> respondToHumanTask(
            @PathVariable String executionId,
            @PathVariable String taskExecutionId,
            @RequestBody HumanTaskResponse response) {
        WorkflowTaskExecution updated = executionService.respondToHumanTask(
                executionId, taskExecutionId, response);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(HumanTaskResponseReceipt.from(updated));
    }
}
