package com.app.api.controller;

import com.app.common.entity.IntegrationCredential;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.model.mcp.McpToolDescriptor;
import com.app.api.dto.CredentialWriteRequest;
import com.app.api.service.IntegrationCredentialService;
import org.springframework.http.HttpStatus;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import org.springframework.lang.NonNull;
import java.util.List;

@RestController
@RequestMapping("/credentials")
@RequiredArgsConstructor
public class IntegrationCredentialController {

    private final IntegrationCredentialService service;

    @PostMapping
    public IntegrationCredential create(@NonNull @RequestBody CredentialWriteRequest request) {
        return service.createCredential(request);
    }

    @PutMapping("/{id}")
    public IntegrationCredential update(@NonNull @PathVariable String id, @NonNull @RequestBody CredentialWriteRequest request) {
        return service.updateCredential(id, request);
    }

    @GetMapping
    public List<IntegrationCredential> list(@RequestParam(required = false) String connectorId) {
        if (connectorId != null && !connectorId.isBlank()) {
            return service.getCredentialsByConnector(connectorId);
        }
        return service.getAllCredentials();
    }

    @GetMapping("/{id}")
    public IntegrationCredential get(@NonNull @PathVariable String id) {
        return service.getCredentialById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Credential", "not found"));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@NonNull @PathVariable String id) {
        service.deleteCredential(id);
    }

    @PostMapping("/{id}/verify")
    public IntegrationCredential verify(@NonNull @PathVariable String id) {
        return service.verifyConnection(id);
    }

    @PostMapping("/{id}/mcp/verify")
    public IntegrationCredential verifyMcp(@NonNull @PathVariable String id) {
        return service.verifyMcpConnection(id);
    }

    @GetMapping("/{id}/mcp/tools")
    public List<McpToolDescriptor> listMcpTools(@NonNull @PathVariable String id) {
        return service.listMcpTools(id);
    }
}
