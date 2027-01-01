package com.app.api.controller;

import com.app.api.dto.ConnectorTestRequest;
import com.app.api.dto.ConnectorTestResult;
import com.app.api.service.ConnectorTestService;
import com.app.api.service.organization.OrganizationAccess;
import com.app.api.service.organization.OrganizationAdminAccess;
import com.app.common.connector.ConnectorManifest;
import com.app.common.exception.ResourceNotFoundException;
import com.app.persistence.connector.ConnectorRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/connectors")
@RequiredArgsConstructor
public class ConnectorController {

    private final ConnectorRegistry connectorRegistry;
    private final ConnectorTestService connectorTestService;
    private final OrganizationAccess organizationAccess;
    private final OrganizationAdminAccess orgAdminAccess;

    @GetMapping
    public List<ConnectorManifest> listAll() {
        return connectorRegistry.listAll(organizationAccess.requireOrganizationId());
    }

    @GetMapping("/{connectorId}")
    public ConnectorManifest get(@PathVariable String connectorId) {
        return connectorRegistry.findById(connectorId, organizationAccess.requireOrganizationId())
                .orElseThrow(() -> new ResourceNotFoundException("ConnectorManifest", connectorId));
    }

    /**
     * Creates an organization connector. The id and ownership fields in the body are ignored; the
     * registry assigns a new id and the caller's organization (C-1).
     */
    @PostMapping
    public ConnectorManifest create(@RequestBody ConnectorManifest manifest) {
        orgAdminAccess.requireOrgAdmin();
        return connectorRegistry.createOrganizationConnector(manifest, organizationAccess.requireOrganizationId());
    }

    /**
     * Updates the caller organization's own connector. SYSTEM connectors and other organizations'
     * connectors are not found for this organization, so they cannot be modified (C-1).
     */
    @PutMapping("/{connectorId}")
    public ConnectorManifest update(@PathVariable String connectorId, @RequestBody ConnectorManifest manifest) {
        orgAdminAccess.requireOrgAdmin();
        manifest.setConnectorId(connectorId);
        return connectorRegistry.updateOrganizationConnector(
                connectorId, manifest, organizationAccess.requireOrganizationId());
    }

    @DeleteMapping("/{connectorId}")
    public void delete(@PathVariable String connectorId) {
        orgAdminAccess.requireOrgAdmin();
        ConnectorManifest existing = connectorRegistry
                .findOrganizationConnector(connectorId, organizationAccess.requireOrganizationId())
                .orElseThrow(() -> new ResourceNotFoundException("ConnectorManifest", connectorId));
        connectorRegistry.delete(existing.getId());
    }

    @PostMapping("/{connectorId}/test")
    public ResponseEntity<ConnectorTestResult> testAction(
            @PathVariable String connectorId,
            @RequestBody ConnectorTestRequest request) {
        ConnectorTestResult result = connectorTestService.testAction(connectorId, request);
        return ResponseEntity.ok(result);
    }
}
