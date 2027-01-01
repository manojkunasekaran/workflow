package com.app.api.controller;

import com.app.api.dto.PublishWorkflowRequest;
import com.app.api.dto.PublishWorkflowResponse;
import com.app.api.dto.RestoreWorkflowVersionRequest;
import com.app.api.dto.RestoreWorkflowVersionResponse;
import com.app.api.dto.TestNodeRequest;
import com.app.api.dto.TestNodeResponse;
import com.app.api.dto.UnpublishWorkflowRequest;
import com.app.api.dto.WorkflowAuditLogResponse;
import com.app.api.dto.WorkflowDefinitionRequest;
import com.app.api.dto.WorkflowDefinitionResponse;
import com.app.api.dto.WorkflowDtoMapper;
import com.app.api.dto.WorkflowVersionResponse;
import com.app.api.dto.WorkflowVersionSummaryResponse;
import com.app.api.service.WorkflowAuditService;
import com.app.api.service.WorkflowDefinitionService;
import com.app.api.service.GuardedManualUnpublishService;
import com.app.api.config.properties.WorkflowApiProperties;
import com.app.persistence.admission.GuardedManualUnpublishWriter;
import jakarta.servlet.http.HttpServletRequest;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.enums.WorkflowAuditAction;
import com.app.common.exception.ResourceNotFoundException;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.lang.NonNull;
import org.springframework.http.ResponseEntity;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/workflows")
@RequiredArgsConstructor
public class WorkflowDefinitionController {

    private final WorkflowDefinitionService service;
    private final WorkflowAuditService auditService;
    private final WorkflowApiProperties workflow;
    private final GuardedManualUnpublishService guardedUnpublish;

    @PostMapping
    public WorkflowDefinitionResponse create(@NonNull @RequestBody WorkflowDefinitionRequest request) {
        WorkflowDtoMapper.MappedWorkflowInput input = WorkflowDtoMapper.toEntityInput(request);
        WorkflowDefinition created = service.createWorkflowDefinition(input.definition(), input.hasInboundSecret());
        return WorkflowDtoMapper.toResponse(created);
    }

    @PutMapping("/{id}")
    public WorkflowDefinitionResponse update(
            @NonNull @PathVariable String id,
            @NonNull @RequestBody WorkflowDefinitionRequest request) {
        WorkflowDtoMapper.MappedWorkflowInput input = WorkflowDtoMapper.toEntityInput(request);
        WorkflowDefinition updated = service.updateWorkflowDefinition(id, input.definition(), input.hasInboundSecret());
        return WorkflowDtoMapper.toResponse(updated);
    }

    @GetMapping
    public List<WorkflowDefinitionResponse> list() {
        return service.getAllWorkflowDefinitions().stream()
                .map(WorkflowDtoMapper::toResponse)
                .toList();
    }

    @GetMapping("/{id}")
    public WorkflowDefinitionResponse get(@NonNull @PathVariable String id) {
        WorkflowDefinition definition = service.getWorkflowDefinitionById(id)
                .orElseThrow(() -> new ResourceNotFoundException("WorkflowDefinition", id));
        return WorkflowDtoMapper.toResponse(definition);
    }

    @DeleteMapping("/{id}")
    public void delete(@NonNull @PathVariable String id) {
        service.deleteWorkflowDefinition(id);
    }

    @PostMapping("/test-node")
    public TestNodeResponse testNode(@RequestBody TestNodeRequest request) {
        return service.testNode(request);
    }

    @PostMapping("/{id}/publish")
    public PublishWorkflowResponse publish(
            @NonNull @PathVariable String id,
            @Valid @RequestBody(required = false) PublishWorkflowRequest request) {
        return service.publishWorkflow(id, request);
    }

    @PostMapping("/{id}/unpublish")
    public ResponseEntity<?> unpublish(
            @NonNull @PathVariable String id,
            @Valid @RequestBody(required = false) UnpublishWorkflowRequest request, HttpServletRequest servletRequest) {
        if (workflow.legacySourceWritesAvailable()) {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON).body(service.unpublishWorkflow(id, request));
        }
        // Required/unknown mode cannot reach the legacy deactivation or full-document writer.
        var result = guardedUnpublish.unpublish(servletRequest, id, request);
        if (result == null || result.status() == null) return manualUnpublishUnavailable();
        return switch (result.status()) {
            case ACCEPTED -> canonicalUuid(result.eventId()) && result.draftVersion() != null
                    && result.previousPublishedVersion() != null && result.committedUpdatedAt() != null
                    ? ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON).body(result)
                    : manualUnpublishUnavailable();
            case DENIED -> manualUnpublishError(HttpStatus.NOT_FOUND, "Workflow unavailable.");
            case CONFLICT -> manualUnpublishError(HttpStatus.CONFLICT, "Workflow revision has changed. Refresh before retrying.");
            case UNSUPPORTED -> manualUnpublishError(HttpStatus.CONFLICT,
                    "Guarded unpublish requires a MANUAL workflow without trigger or form registrations.");
            case UNAVAILABLE -> manualUnpublishUnavailable();
            case RECONCILIATION_REQUIRED -> manualUnpublishError(HttpStatus.SERVICE_UNAVAILABLE,
                    "Workflow change not confirmed. Refresh and reconcile before retrying.");
        };
    }

    private static boolean canonicalUuid(String value) {
        if (value == null || value.length() != 36) return false;
        try { return UUID.fromString(value).toString().equals(value); }
        catch (IllegalArgumentException invalid) { return false; }
    }

    private static ResponseEntity<Map<String, String>> manualUnpublishUnavailable() {
        return manualUnpublishError(HttpStatus.SERVICE_UNAVAILABLE, "Guarded manual unpublish unavailable.");
    }

    private static ResponseEntity<Map<String, String>> manualUnpublishError(HttpStatus status, String message) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("message", message));
    }

    @GetMapping("/{id}/versions")
    public Page<WorkflowVersionSummaryResponse> listVersions(
            @NonNull @PathVariable String id,
            @RequestParam(defaultValue = "true") boolean includeBackups,
            @PageableDefault(size = 20, sort = "version", direction = Sort.Direction.DESC) Pageable pageable) {
        return service.listVersions(id, includeBackups, pageable);
    }

    @GetMapping("/{id}/versions/{version}")
    public WorkflowVersionResponse getVersion(
            @NonNull @PathVariable String id,
            @PathVariable int version) {
        return service.getVersion(id, version);
    }

    @PostMapping("/{id}/versions/{version}/restore")
    public RestoreWorkflowVersionResponse restoreVersion(
            @NonNull @PathVariable String id,
            @PathVariable int version,
            @Valid @RequestBody(required = false) RestoreWorkflowVersionRequest request) {
        return service.restoreVersion(id, version, request);
    }

    @GetMapping("/{id}/audits")
    public Page<WorkflowAuditLogResponse> listWorkflowAudits(
            @NonNull @PathVariable String id,
            @RequestParam(required = false) WorkflowAuditAction action,
            @PageableDefault(size = 20, sort = "timestamp", direction = Sort.Direction.DESC) Pageable pageable) {
        return auditService.getWorkflowAudits(id, action, pageable);
    }
}
