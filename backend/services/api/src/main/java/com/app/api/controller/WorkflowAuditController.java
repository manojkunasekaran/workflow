package com.app.api.controller;

import com.app.api.audit.AuditedRequestHandoff;
import com.app.persistence.admission.CanonicalRequestAuditStore.Route;

import com.app.api.dto.WorkflowAuditLogResponse;
import com.app.api.service.WorkflowAuditService;
import com.app.common.enums.WorkflowAuditAction;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

/**
 * Organization-scoped workflow audit log query endpoint.
 * Audit entries are append-only; no mutation endpoints are exposed.
 */
@RestController
@RequestMapping("/audits")
@RequiredArgsConstructor
public class WorkflowAuditController {

    private final WorkflowAuditService auditService;

    @GetMapping
    @AuditedRequestHandoff(Route.ORGANIZATION_AUDIT_LIST)
    public Page<WorkflowAuditLogResponse> listOrganizationAudits(
            @RequestParam(required = false) String workflowDefinitionId,
            @RequestParam(required = false) WorkflowAuditAction action,
            @RequestParam(required = false) String actor,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @PageableDefault(size = 20, sort = "timestamp", direction = Sort.Direction.DESC) Pageable pageable) {
        return auditService.getOrganizationAudits(workflowDefinitionId, action, actor, from, to, pageable);
    }
}
