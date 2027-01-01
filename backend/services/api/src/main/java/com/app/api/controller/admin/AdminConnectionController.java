package com.app.api.controller.admin;

import com.app.api.service.IntegrationCredentialService;
import com.app.api.service.auth.PlatformAdminAccess;
import com.app.common.entity.IntegrationCredential;
import com.app.api.dto.CredentialWriteRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Controller for managing PLATFORM level connections.
 * These are credentials created by the SaaS administrator that are shared globally as fallbacks.
 */
@RestController
@RequestMapping("/api/v1/admin/connections")
@RequiredArgsConstructor
public class AdminConnectionController {

    private final IntegrationCredentialService credentialService;
    private final PlatformAdminAccess platformAdminAccess;

    @PostMapping
    public ResponseEntity<IntegrationCredential> createSystemConnection(@RequestBody CredentialWriteRequest request) {
        // Defence in depth: the session filter already gates /api/v1/admin/**, this assertion keeps the rule local.
        platformAdminAccess.requirePlatformAdmin();
        return ResponseEntity.ok(credentialService.createPlatformCredential(request));
    }

    @PutMapping("/{id}")
    public ResponseEntity<IntegrationCredential> updateSystemConnection(@PathVariable String id, @RequestBody CredentialWriteRequest request) {
        platformAdminAccess.requirePlatformAdmin();
        return ResponseEntity.ok(credentialService.updatePlatformCredential(id, request));
    }

}
