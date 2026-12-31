package com.app.api.service;

import com.app.common.connector.ConnectorManifest;
import com.app.common.connector.VerifyAction;
import com.app.common.connector.ConnectorAuthType;
import com.app.common.constant.IntegrationCredentialTypes;
import com.app.common.entity.IntegrationCredential;
import com.app.common.exception.AccessDeniedException;
import com.app.common.entity.McpTransport;
import com.app.common.model.mcp.McpToolDescriptor;
import com.app.api.context.AuthContext;
import com.app.api.context.OrganizationContext;
import com.app.api.service.organization.OrganizationAccess;
import com.app.crypto.util.EncryptionService;
import com.app.capability.mcp.api.McpToolDiscoveryService;
import com.app.capability.mcp.api.McpStdioPolicy;
import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.api.service.auth.CredentialLookup;
import com.app.common.net.OutboundUrlGuard;
import com.app.persistence.connector.ConnectorRegistry;
import com.app.persistence.repository.IntegrationCredentialRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.types.ObjectId;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class IntegrationCredentialService {

    private final IntegrationCredentialRepository repository;
    private final EncryptionService encryptionService;
    private final ConnectorRegistry connectorRegistry;
    private final RestTemplate restTemplate;
    private final McpToolDiscoveryService mcpToolDiscoveryService;
    private final OrganizationAccess organizationAccess;
    private final McpStdioPolicy mcpStdioPolicy;
    private final WorkflowSecurityProperties securityProperties;

    public IntegrationCredential createCredential(@NonNull IntegrationCredential credential) {
        if (credential.getId() == null) {
            credential.setId(UUID.randomUUID().toString());
        }
        
        if (credential.getCredentialScope() == com.app.common.entity.CredentialScope.PLATFORM) {
            // PLATFORM credentials are shared fallbacks for every tenant: only platform administrators may create them.
            if (!AuthContext.isPlatformAdmin()) {
                throw new AccessDeniedException("Only platform administrators can create platform connections.");
            }
            credential.setOrganizationId(null);
            credential.setUserId(null);
        } else if (credential.getOrganizationId() != null && !credential.getOrganizationId().isBlank()) {
            String presetOrg = credential.getOrganizationId().trim();
            String contextOrg = OrganizationContext.getOrganizationId();
            if (contextOrg != null && !contextOrg.isBlank()) {
                organizationAccess.assertSameOrganization(presetOrg);
            } else {
                organizationAccess.assertOrganizationExists(presetOrg);
            }
            credential.setOrganizationId(presetOrg);
        } else {
            credential.setOrganizationId(organizationAccess.requireOrganizationId());
        }
        applyOwnership(credential);

        validateMcpFields(credential);
        applyMcpDefaults(credential);
        
        // Encrypt the credentials map before saving
        if (credential.getCredentials() != null) {
            credential.setCredentials(encryptionService.encryptMap(credential.getCredentials()));
        }
        
        IntegrationCredential saved = repository.save(credential);
        return maskCredentials(saved);
    }
    
    private IntegrationCredential findAndVerifyAccess(String id) {
        IntegrationCredential credential = repository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Credential not found"));

        if (credential.getCredentialScope() == com.app.common.entity.CredentialScope.PLATFORM) {
            // Platform-scoped credentials can only be read/modified by platform administrators.
            // Any non-platform-admin attempting to mutate a PLATFORM credential is denied.
            if (!com.app.api.context.AuthContext.isPlatformAdmin()) {
                // Return 404 to prevent enumeration of platform credential IDs by tenant users.
                throw new com.app.common.exception.ResourceNotFoundException("Credential", id);
            }
        } else {
            organizationAccess.assertSameOrganization(credential.getOrganizationId());
            // Personal credentials belong to one member. Other members get 404, platform administrators may manage them.
            if (credential.getCredentialScope() != com.app.common.entity.CredentialScope.ORG_SHARED
                    && !AuthContext.isPlatformAdmin()
                    && !CredentialLookup.isCallerOwner(credential)) {
                throw new com.app.common.exception.ResourceNotFoundException("Credential", id);
            }
        }
        return credential;
    }

    /**
     * Sets the owner server-side. A PERSONAL credential belongs to the authenticated caller, and an ORG_SHARED
     * credential has no owner. A request body cannot choose another owner (mass-assignment guard). Background
     * callers such as the OAuth callback have no caller, so their supplied owner is kept.
     */
    private void applyOwnership(IntegrationCredential credential) {
        if (credential.getCredentialScope() == null) {
            credential.setCredentialScope(com.app.common.entity.CredentialScope.PERSONAL);
        }
        if (credential.getCredentialScope() == com.app.common.entity.CredentialScope.ORG_SHARED
                || credential.getCredentialScope() == com.app.common.entity.CredentialScope.PLATFORM) {
            credential.setUserId(null);
            return;
        }
        ObjectId caller = AuthContext.currentUserIdOrNull();
        if (caller != null) {
            credential.setUserId(caller.toHexString());
        }
    }

    public IntegrationCredential updateCredential(@NonNull String id, @NonNull IntegrationCredential updateRequest) {
        IntegrationCredential existing = findAndVerifyAccess(id);
                
        existing.setName(updateRequest.getName());

        if (IntegrationCredentialTypes.MCP_SERVER.equals(existing.getType())) {
            existing.setMcpServerUrl(updateRequest.getMcpServerUrl());
            existing.setMcpEndpointPath(updateRequest.getMcpEndpointPath());
            existing.setMcpTransport(updateRequest.getMcpTransport());
            existing.setMcpStdioCommand(updateRequest.getMcpStdioCommand());
            existing.setMcpStdioArgs(updateRequest.getMcpStdioArgs());
            validateMcpFields(existing);
            applyMcpDefaults(existing);
        }
        
        // If the update request provides new credentials, we must encrypt them.
        // The frontend will send actual values if updated, or an empty map if unchanged,
        // or a map with masked values. We only update fields that are not masked.
        if (updateRequest.getCredentials() != null) {
            Map<String, String> currentEncrypted = existing.getCredentials();
            Map<String, String> newRaw = updateRequest.getCredentials();

            Map<String, String> updatedEncrypted = new HashMap<>(currentEncrypted != null ? currentEncrypted : new HashMap<>());

            if (IntegrationCredentialTypes.MCP_SERVER.equals(existing.getType())) {
                updatedEncrypted.keySet().removeAll(java.util.Set.of(
                        "token", "username", "password", "headerName", "headerValue"));
            }

            for (Map.Entry<String, String> entry : newRaw.entrySet()) {
                String key = entry.getKey();
                String val = entry.getValue();

                if (val != null && !val.equals("********") && !val.isBlank()) {
                    updatedEncrypted.put(key, encryptionService.encrypt(val));
                } else if (val != null && val.equals("********")
                        && currentEncrypted != null && currentEncrypted.containsKey(key)) {
                    updatedEncrypted.put(key, currentEncrypted.get(key));
                }
            }
            existing.setCredentials(updatedEncrypted);
        }
        
        IntegrationCredential saved = repository.save(existing);
        return maskCredentials(saved);
    }

    public List<IntegrationCredential> getAllCredentials() {
        return repository.findByOrganizationId(organizationAccess.requireOrganizationId()).stream()
                .filter(this::isVisibleToCaller)
                .map(this::maskCredentials)
                .collect(Collectors.toList());
    }

    public List<IntegrationCredential> getCredentialsByConnector(@NonNull String connectorId) {
        return repository.findByOrganizationIdAndConnectorId(
                organizationAccess.requireOrganizationId(), connectorId).stream()
                .filter(this::isVisibleToCaller)
                .map(this::maskCredentials)
                .collect(Collectors.toList());
    }

    /** Organization-shared credentials are visible to all members; personal ones only to their owner (and platform admins). */
    private boolean isVisibleToCaller(IntegrationCredential credential) {
        return credential.getCredentialScope() == com.app.common.entity.CredentialScope.ORG_SHARED
                || AuthContext.isPlatformAdmin()
                || CredentialLookup.isCallerOwner(credential);
    }

    public Optional<IntegrationCredential> getCredentialById(@NonNull String id) {
        try {
            return Optional.of(maskCredentials(findAndVerifyAccess(id)));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    public void deleteCredential(@NonNull String id) {
        try {
            repository.delete(findAndVerifyAccess(id));
        } catch (IllegalArgumentException e) {
            // ignore
        }
    }
    
    /**
     * Verifies the connection by making a call to the verifyAction endpoint.
     */
    public IntegrationCredential verifyConnection(@NonNull String id) {
        IntegrationCredential credential = findAndVerifyAccess(id);

        if (IntegrationCredentialTypes.MCP_SERVER.equals(credential.getType())) {
            throw new IllegalArgumentException("Use /credentials/{id}/mcp/verify for MCP server credentials");
        }
        
        Optional<ConnectorManifest> manifestOpt = connectorRegistry.findById(credential.getConnectorId());
        if (manifestOpt.isEmpty()) {
            credential.setConnectionStatus(com.app.common.entity.ConnectionStatus.ERROR);
            return maskCredentials(repository.save(credential));
        }
        
        ConnectorManifest manifest = manifestOpt.get();
        VerifyAction verifyAction = manifest.getVerifyAction();
        
        if (verifyAction == null || verifyAction.getPath() == null || verifyAction.getPath().isBlank()) {
            // No verify action defined, assume active
            credential.setConnectionStatus(com.app.common.entity.ConnectionStatus.ACTIVE);
            credential.setConnectedAs("Verified Account");
            return maskCredentials(repository.save(credential));
        }
        
        try {
            // The manifest comes from the platform registry (SYSTEM scope only). The guard is checked before
            // any credential is attached, so a non-routable base URL never receives a token.
            String url = manifest.getBaseUrl() + verifyAction.getPath();
            OutboundUrlGuard.requireAllowed(url, securityProperties.isAllowPrivateOutbound());
            HttpHeaders headers = new HttpHeaders();
            if (verifyAction.getHeaders() != null) {
                verifyAction.getHeaders().forEach(headers::add);
            }
            
            Map<String, String> plainCreds = encryptionService.decryptMap(credential.getCredentials());
            applyAuth(manifest, plainCreds, headers);
            
            HttpEntity<?> request = new HttpEntity<>(headers);
            ResponseEntity<String> response = restTemplate.exchange(
                    url, 
                    HttpMethod.valueOf(verifyAction.getMethod().toUpperCase()), 
                    request, 
                    String.class
            );
            
            if (response.getStatusCode().is2xxSuccessful()) {
                credential.setConnectionStatus(com.app.common.entity.ConnectionStatus.ACTIVE);
                credential.setConnectedAs("Verified Account");
            } else {
                credential.setConnectionStatus(com.app.common.entity.ConnectionStatus.ERROR);
            }
        } catch (HttpStatusCodeException e) {
            // Upstream bodies, status text and exception causes may contain echoed credentials.
            log.error("Credential verification failed: HTTP {}", e.getStatusCode().value());
            if (e.getStatusCode().is4xxClientError()) {
                credential.setConnectionStatus(com.app.common.entity.ConnectionStatus.REVOKED);
            } else {
                credential.setConnectionStatus(com.app.common.entity.ConnectionStatus.ERROR);
            }
        } catch (Exception e) {
            log.error("Credential verification failed: UNAVAILABLE");
            credential.setConnectionStatus(com.app.common.entity.ConnectionStatus.ERROR);
        }
        
        return maskCredentials(repository.save(credential));
    }

    public IntegrationCredential verifyMcpConnection(@NonNull String id) {
        IntegrationCredential credential = findAndVerifyAccess(id);
        requireMcpServerCredential(credential);

        try {
            Map<String, String> plainCreds = encryptionService.decryptMap(credential.getCredentials());
            List<McpToolDescriptor> tools = mcpToolDiscoveryService.listTools(credential, plainCreds);
            credential.setConnectionStatus(com.app.common.entity.ConnectionStatus.ACTIVE);
            credential.setConnectedAs(tools.size() + " tools available");
        } catch (Exception e) {
            log.error("MCP credential verification failed: UNAVAILABLE");
            credential.setConnectionStatus(com.app.common.entity.ConnectionStatus.ERROR);
            credential.setConnectedAs(null);
        }

        return maskCredentials(repository.save(credential));
    }

    public List<McpToolDescriptor> listMcpTools(@NonNull String id) {
        IntegrationCredential credential = findAndVerifyAccess(id);
        requireMcpServerCredential(credential);
        Map<String, String> plainCreds = encryptionService.decryptMap(credential.getCredentials());
        return mcpToolDiscoveryService.listTools(credential, plainCreds);
    }

    void validateMcpFields(@NonNull IntegrationCredential credential) {
        if (!IntegrationCredentialTypes.MCP_SERVER.equals(credential.getType())) {
            return;
        }

        McpTransport transport = credential.getMcpTransport() != null
                ? credential.getMcpTransport()
                : McpTransport.STREAMABLE_HTTP;

        if (transport == McpTransport.STDIO) {
            if (!mcpStdioPolicy.isStdioPermitted()) {
                throw new IllegalArgumentException(
                        "STDIO transport is not permitted for this integration. It is available only to platform administrators when enabled by the platform.");
            }
            if (credential.getMcpStdioCommand() == null || credential.getMcpStdioCommand().isBlank()) {
                throw new IllegalArgumentException("MCP stdio command is required");
            }
            return;
        }

        String serverUrl = credential.getMcpServerUrl();
        if (serverUrl == null || serverUrl.isBlank()) {
            throw new IllegalArgumentException("MCP server URL is required");
        }

        URI uri;
        try {
            uri = URI.create(serverUrl.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("MCP server URL is not a valid URI");
        }

        String scheme = uri.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("MCP server URL must use http or https");
        }

        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("MCP server URL must include a valid host");
        }
    }

    private void applyMcpDefaults(@NonNull IntegrationCredential credential) {
        if (!IntegrationCredentialTypes.MCP_SERVER.equals(credential.getType())) {
            return;
        }
        if (credential.getMcpEndpointPath() == null || credential.getMcpEndpointPath().isBlank()) {
            credential.setMcpEndpointPath("/mcp");
        }
        if (credential.getMcpTransport() == null) {
            credential.setMcpTransport(McpTransport.STREAMABLE_HTTP);
        }
    }

    private void requireMcpServerCredential(@NonNull IntegrationCredential credential) {
        if (!IntegrationCredentialTypes.MCP_SERVER.equals(credential.getType())) {
            throw new IllegalArgumentException("Credential is not an MCP server connection");
        }
    }
    
    private void applyAuth(ConnectorManifest manifest, Map<String, String> creds, HttpHeaders headers) {
        if (manifest.getAuthType() == ConnectorAuthType.NONE || creds == null) {
            return;
        }

        switch (manifest.getAuthType()) {
            case BEARER_TOKEN -> {
                String token = creds.get("token");
                if (token != null) {
                    String prefix = manifest.getAuthHeaderPrefix() != null ? manifest.getAuthHeaderPrefix() : "Bearer ";
                    headers.add(HttpHeaders.AUTHORIZATION, prefix + token);
                }
            }
            case API_KEY -> {
                String headerName = manifest.getAuthHeaderName();
                if (headerName != null && creds.get("apiKey") != null) {
                    headers.add(headerName, creds.get("apiKey"));
                }
            }
            case BASIC_AUTH -> {
                String username = creds.get("username");
                String password = creds.get("password");
                if (username != null && password != null) {
                    String encoded = Base64.getEncoder().encodeToString(
                            (username + ":" + password).getBytes());
                    headers.add(HttpHeaders.AUTHORIZATION, "Basic " + encoded);
                }
            }
            case CUSTOM_HEADER, OAUTH2 -> {
                if (manifest.getAuthType() == ConnectorAuthType.OAUTH2 && creds.containsKey("access_token")) {
                    headers.add(HttpHeaders.AUTHORIZATION, "Bearer " + creds.get("access_token"));
                } else {
                    creds.forEach(headers::add);
                }
            }
        }
    }
    
    /**
     * Masks the credentials map for returning to the UI.
     * We don't send the encrypted strings to the UI either, just a mask.
     */
    private IntegrationCredential maskCredentials(IntegrationCredential original) {
        IntegrationCredential masked = new IntegrationCredential();
        masked.setId(original.getId());
        masked.setOrganizationId(original.getOrganizationId());
        masked.setName(original.getName());
        masked.setType(original.getType());
        masked.setConnectorId(original.getConnectorId());
        masked.setCreatedAt(original.getCreatedAt());
        masked.setUpdatedAt(original.getUpdatedAt());
        masked.setConnectionStatus(original.getConnectionStatus());
        masked.setConnectedAs(original.getConnectedAs());
        masked.setUserId(original.getUserId());
        masked.setLastUsedAt(original.getLastUsedAt());
        masked.setCredentialScope(original.getCredentialScope());
        masked.setMcpServerUrl(original.getMcpServerUrl());
        masked.setMcpEndpointPath(original.getMcpEndpointPath());
        masked.setMcpTransport(original.getMcpTransport());
        masked.setMcpStdioCommand(original.getMcpStdioCommand());
        masked.setMcpStdioArgs(original.getMcpStdioArgs());
        
        if (original.getCredentials() != null) {
            Map<String, String> maskedMap = new HashMap<>();
            original.getCredentials().keySet().forEach(k -> maskedMap.put(k, "********"));
            masked.setCredentials(maskedMap);
        }
        return masked;
    }
}
