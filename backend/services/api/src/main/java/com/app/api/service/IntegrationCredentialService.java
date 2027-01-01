package com.app.api.service;

import com.app.api.config.AuthProperties;
import com.app.api.dto.CredentialWriteRequest;
import com.app.api.exception.CredentialMutationRejected;
import com.app.api.exception.WorkflowSourceWriterUnavailableException;
import com.app.common.auth.AuthMode;
import com.app.common.auth.OrganizationRole;
import com.app.common.entity.ConnectionStatus;
import com.app.common.entity.CredentialScope;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.exception.UnauthorizedException;
import com.app.common.exception.ValidationException;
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
import com.app.persistence.repository.CredentialMutationStore;
import com.app.persistence.repository.IntegrationCredentialRepository;
import com.app.persistence.repository.OrganizationMembershipRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.types.ObjectId;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class IntegrationCredentialService {

    private final IntegrationCredentialRepository repository;
    private final EncryptionService encryptionService;
    private final McpToolDiscoveryService mcpToolDiscoveryService;
    private final OrganizationAccess organizationAccess;
    private final McpStdioPolicy mcpStdioPolicy;
    private final WorkflowSecurityProperties securityProperties;
    private final CredentialMutationStore mutations;
    private final OrganizationMembershipRepository memberships;
    private final AuthProperties authProperties;
    private final WorkflowSourceWriteGuard sourceWriteGuard;

    private static final String MASK = "********";
    private static final Set<String> MCP_AUTH_FIELDS = Set.of("token", "username", "password", "headerName", "headerValue");
    private static final Set<String> OAUTH_ISSUED_FIELDS = Set.of("accesstoken", "refreshtoken", "idtoken",
            "oauthclientid", "oauthclientsecret", "codeverifier");
    // Provider/database transport selectors may also be encrypted map entries.
    private static final Set<String> DESTINATION_FIELDS = Set.of(
            "host", "port", "database", "server", "endpoint", "endpointurl", "url", "baseurl",
            "providerurl", "tokenurl", "connectionurl", "connectionstring", "uri", "region",
            "security", "scheme", "protocol", "ssl", "tls", "deployment", "tenantid", "accountid");

    public IntegrationCredential createCredential(@NonNull CredentialWriteRequest request) {
        requireServerAssignedId(request.id());
        CredentialScope scope = request.credentialScope() == null ? CredentialScope.PERSONAL : request.credentialScope();
        if (scope == CredentialScope.PLATFORM) {
            throw new AccessDeniedException("Platform credentials use the platform administration endpoint.");
        }
        String organization = organizationAccess.requireOrganizationId();
        ObjectId actor = requireActor();
        requireMembership(actor, organization, scope == CredentialScope.ORG_SHARED);
        requireWriteMode(scope);

        IntegrationCredential candidate = fromRequest(request, scope);
        candidate.setOrganizationId(organization);
        candidate.setUserId(scope == CredentialScope.PERSONAL ? actor.toHexString() : null);
        return insert(candidate);
    }

    public IntegrationCredential createPlatformCredential(@NonNull CredentialWriteRequest request) {
        requireServerAssignedId(request.id());
        requirePlatformActor();
        if (request.credentialScope() != null && request.credentialScope() != CredentialScope.PLATFORM) {
            throw new ValidationException("Invalid credential scope for this endpoint.");
        }
        requireWriteMode(CredentialScope.PLATFORM);
        return insert(fromRequest(request, CredentialScope.PLATFORM));
    }

    /** Internal callback only: its independently verified initiating session supplies the actor, not JSON. */
    public IntegrationCredential createOAuthCredential(@NonNull IntegrationCredential candidate) {
        requireServerAssignedId(candidate.getId());
        ObjectId actor = requireActor();
        String organization = organizationAccess.requireOrganizationId();
        if (!organization.equals(candidate.getOrganizationId()) || !actor.toHexString().equals(candidate.getUserId())
                || candidate.getCredentialScope() != CredentialScope.PERSONAL
                || !"OAUTH2".equals(candidate.getType()) || !"oauth2".equals(candidate.getTokenType())) {
            throw new AccessDeniedException("OAuth credential authority could not be verified.");
        }
        requireMembership(actor, organization, false);
        requireWriteMode(CredentialScope.PERSONAL);
        return insert(candidate);
    }

    private IntegrationCredential insert(IntegrationCredential candidate) {
        applyMcpDefaults(candidate);
        validateMcpFields(candidate);
        if (candidate.getCredentials() != null) {
            if (candidate.getCredentials().values().stream().anyMatch(MASK::equals)) {
                throw new ValidationException("New credentials require real values.");
            }
            candidate.setCredentials(encryptionService.encryptMap(candidate.getCredentials()));
        }
        candidate.setId(UUID.randomUUID().toString());
        candidate.setWriteRevision(UUID.randomUUID().toString());
        try {
            return maskCredentials(repository.insert(candidate));
        } catch (DuplicateKeyException duplicate) {
            throw new CredentialMutationRejected(CredentialMutationRejected.Reason.CONFLICT);
        }
    }

    private static IntegrationCredential fromRequest(CredentialWriteRequest request, CredentialScope scope) {
        if ("OAUTH2".equalsIgnoreCase(request.type())) {
            throw new ValidationException("OAuth credentials must be connected through OAuth.");
        }
        rejectClientOAuthFields(request.credentials());
        IntegrationCredential value = new IntegrationCredential();
        value.setName(request.name());
        value.setType(request.type());
        value.setConnectorId(request.connectorId());
        value.setCredentialScope(scope);
        value.setCredentials(request.credentials());
        if (IntegrationCredentialTypes.MCP_SERVER.equals(request.type())) {
            value.setMcpServerUrl(request.mcpServerUrl());
            value.setMcpEndpointPath(request.mcpEndpointPath());
            value.setMcpTransport(request.mcpTransport());
            value.setMcpStdioCommand(request.mcpStdioCommand());
            value.setMcpStdioArgs(request.mcpStdioArgs());
        }
        return value;
    }

    private Optional<IntegrationCredential> findTenantCredential(String id) {
        requireCredentialId(id);
        String organization = organizationAccess.requireOrganizationId();
        requireMembership(requireActor(), organization, false);
        return repository.findByIdAndOrganizationId(id, organization)
                .filter(c -> organization.equals(c.getOrganizationId()))
                .filter(this::isVisibleToTenantCaller);
    }

    private boolean isVisibleToTenantCaller(IntegrationCredential credential) {
        return (credential.getCredentialScope() == CredentialScope.ORG_SHARED && credential.getUserId() == null)
                || (credential.getCredentialScope() == CredentialScope.PERSONAL && CredentialLookup.isCallerOwner(credential));
    }

    private IntegrationCredential requireTenantCredential(String id) {
        return findTenantCredential(id).orElseThrow(() -> new ResourceNotFoundException("Credential", "not found"));
    }

    private ObjectId requireTenantManagement(IntegrationCredential existing) {
        ObjectId actor = requireActor();
        String organization = organizationAccess.requireOrganizationId();
        if (!organization.equals(existing.getOrganizationId()) || !isVisibleToTenantCaller(existing)) {
            throw new ResourceNotFoundException("Credential", "not found");
        }
        requireMembership(actor, organization, existing.getCredentialScope() == CredentialScope.ORG_SHARED);
        requireWriteMode(existing.getCredentialScope());
        return actor;
    }

    private void requireMembership(ObjectId actor, String organization, boolean admin) {
        boolean currentMember = memberships.findByUserIdAndOrganizationId(actor, organization)
                .filter(row -> actor.equals(row.getUserId()) && organization.equals(row.getOrganizationId()))
                .map(row -> row.getRole() == OrganizationRole.ORGANIZATION_ADMIN
                        || (!admin && row.getRole() == OrganizationRole.MEMBER))
                .orElse(false);
        if (!currentMember) throw new AccessDeniedException(admin
                ? "Organization administrator access required." : "Organization membership required.");
    }

    private void requireWriteMode(CredentialScope scope) {
        try {
            sourceWriteGuard.requireLegacyWrites();
        } catch (WorkflowSourceWriterUnavailableException unavailable) {
            throw new CredentialMutationRejected(CredentialMutationRejected.Reason.UNAVAILABLE);
        }
        AuthMode mode = authProperties.getMode();
        // Live shared/platform grants require atomic authority fencing and mutation audit.
        // Executing with a legacy or platform role is not a substitute.
        if (mode == null || (scope != CredentialScope.PERSONAL && mode != AuthMode.DEMO)) {
            throw new CredentialMutationRejected(CredentialMutationRejected.Reason.UNAVAILABLE);
        }
    }

    private static ObjectId requireActor() {
        ObjectId actor = AuthContext.currentUserIdOrNull();
        if (actor == null) throw new UnauthorizedException("Sign in required.");
        return actor;
    }

    private static ObjectId requirePlatformActor() {
        ObjectId actor = requireActor();
        if (!AuthContext.isPlatformAdmin()) throw new AccessDeniedException("Platform administrator access required.");
        return actor;
    }

    private static void requireServerAssignedId(String bodyId) {
        if (bodyId != null) throw new ValidationException("A credential ID cannot be supplied in the request body.");
    }

    private static void requireCredentialId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,128}")) throw new ValidationException("Invalid credential ID.");
    }

    public IntegrationCredential updateCredential(@NonNull String id, @NonNull CredentialWriteRequest request) {
        requireServerAssignedId(request.id());
        IntegrationCredential existing = requireTenantCredential(id);
        requireTenantManagement(existing);
        return edit(existing, request, false);
    }

    public IntegrationCredential updatePlatformCredential(@NonNull String id, @NonNull CredentialWriteRequest request) {
        requireServerAssignedId(request.id());
        requireCredentialId(id);
        requirePlatformActor();
        IntegrationCredential existing = repository.findById(id)
                .filter(c -> c.getCredentialScope() == CredentialScope.PLATFORM
                        && c.getOrganizationId() == null && c.getUserId() == null)
                .orElseThrow(() -> new ResourceNotFoundException("Credential", "not found"));
        requireWriteMode(CredentialScope.PLATFORM);
        return edit(existing, request, true);
    }

    private IntegrationCredential edit(IntegrationCredential existing, CredentialWriteRequest request, boolean platform) {
        if ((request.credentialScope() != null && request.credentialScope() != existing.getCredentialScope())
                || (request.type() != null && !Objects.equals(request.type(), existing.getType()))
                || (request.connectorId() != null && !Objects.equals(request.connectorId(), existing.getConnectorId())
                    && !(request.connectorId().isBlank() && existing.getConnectorId() == null))) {
            throw new ValidationException("Create a new credential to change its scope, type or connector.");
        }
        boolean mcp = IntegrationCredentialTypes.MCP_SERVER.equals(existing.getType());
        if (mcp) requireSameMcpDestination(existing, request);
        Map<String, String> encrypted = replaceSubmittedSecrets(existing, request.credentials(), mcp);
        String name = request.name() == null ? existing.getName() : request.name();
        // Re-read current tenant membership after patch preparation. Scope and write
        // revision must still match the loaded row in the actual atomic update.
        ObjectId actor = platform ? requirePlatformActor() : requireTenantManagement(existing);
        if (platform) requireWriteMode(CredentialScope.PLATFORM);
        return maskCredentials(requireChanged(mutations.edit(existing, name, encrypted,
                !Objects.equals(existing.getCredentials(), encrypted), actor.toHexString())));
    }

    private Map<String, String> replaceSubmittedSecrets(IntegrationCredential existing, Map<String, String> submitted, boolean mcp) {
        Map<String, String> before = existing.getCredentials();
        if (submitted == null || (submitted.isEmpty() && !mcp)) return before;
        if (existing.getTokenType() != null) {
            throw new ValidationException("Reconnect through OAuth to replace OAuth credentials.");
        }
        rejectClientOAuthFields(submitted);
        Map<String, String> encrypted = before == null ? new HashMap<>() : new HashMap<>(before);
        if (mcp) encrypted.keySet().removeAll(MCP_AUTH_FIELDS);
        for (Map.Entry<String, String> entry : submitted.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (key == null || key.isBlank()) throw new ValidationException("Invalid credential field.");
            if (MASK.equals(value)) {
                if (before != null && before.containsKey(key)) encrypted.put(key, before.get(key));
            } else if (value != null && !value.isBlank()) {
                if (DESTINATION_FIELDS.contains(normalizedField(key))) {
                    throw new ValidationException("Create a new credential to change its destination.");
                }
                encrypted.put(key, encryptionService.encrypt(value));
            }
        }
        return encrypted.isEmpty() && before == null ? null : encrypted;
    }

    private static void rejectClientOAuthFields(Map<String, String> submitted) {
        if (submitted == null) return;
        if (submitted.keySet().stream().anyMatch(key -> key != null && OAUTH_ISSUED_FIELDS.contains(normalizedField(key)))) {
            throw new ValidationException("OAuth credentials must be connected through OAuth.");
        }
    }

    private static String normalizedField(String key) {
        return key.toLowerCase(Locale.ROOT).replace("-", "").replace("_", "");
    }

    private static void requireSameMcpDestination(IntegrationCredential existing, CredentialWriteRequest request) {
        if (!sameIfSupplied(request.mcpServerUrl(), existing.getMcpServerUrl())
                || !sameIfSupplied(request.mcpEndpointPath(), defaultMcpPath(existing.getMcpEndpointPath()))
                || !sameIfSupplied(request.mcpTransport(), existing.getMcpTransport() == null
                        ? McpTransport.STREAMABLE_HTTP : existing.getMcpTransport())
                || !sameIfSupplied(request.mcpStdioCommand(), existing.getMcpStdioCommand())
                || !sameIfSupplied(request.mcpStdioArgs(), existing.getMcpStdioArgs() == null
                        ? List.of() : existing.getMcpStdioArgs())) {
            throw new ValidationException("Create a new credential to change its destination.");
        }
    }

    private static boolean sameIfSupplied(Object submitted, Object existing) {
        return submitted == null || Objects.equals(submitted, existing);
    }

    private static String defaultMcpPath(String path) {
        return path == null || path.isBlank() ? "/mcp" : path;
    }

    private static IntegrationCredential requireChanged(Optional<IntegrationCredential> changed) {
        return changed.orElseThrow(() -> new CredentialMutationRejected(CredentialMutationRejected.Reason.CONFLICT));
    }

    public List<IntegrationCredential> getAllCredentials() {
        String organization = organizationAccess.requireOrganizationId();
        requireMembership(requireActor(), organization, false);
        return repository.findByOrganizationId(organization).stream()
                .filter(c -> organization.equals(c.getOrganizationId()))
                .filter(this::isVisibleToTenantCaller)
                .map(this::maskCredentials)
                .toList();
    }

    public List<IntegrationCredential> getCredentialsByConnector(@NonNull String connectorId) {
        String organization = organizationAccess.requireOrganizationId();
        requireMembership(requireActor(), organization, false);
        return repository.findByOrganizationIdAndConnectorId(organization, connectorId).stream()
                .filter(c -> organization.equals(c.getOrganizationId()))
                .filter(this::isVisibleToTenantCaller)
                .map(this::maskCredentials)
                .toList();
    }

    public Optional<IntegrationCredential> getCredentialById(@NonNull String id) {
        return findTenantCredential(id).map(this::maskCredentials);
    }

    public void deleteCredential(@NonNull String id) {
        IntegrationCredential existing = requireTenantCredential(id);
        requireTenantManagement(existing);
        if (!mutations.delete(existing)) {
            throw new CredentialMutationRejected(CredentialMutationRejected.Reason.CONFLICT);
        }
    }

    public IntegrationCredential verifyConnection(@NonNull String id) {
        requireTenantManagement(requireTenantCredential(id));
        // A registry URL (even SYSTEM scope) and generic HTTP client do not prove
        // the credential's approved origin or prevent redirect-based forwarding.
        throw new CredentialMutationRejected(CredentialMutationRejected.Reason.UNAVAILABLE);
    }

    public IntegrationCredential verifyMcpConnection(@NonNull String id) {
        IntegrationCredential credential = requireTenantCredential(id);
        requireTenantManagement(credential);
        requireMcpServerCredential(credential);
        requireMcpDiscoveryAvailable(credential);

        ConnectionStatus result;
        String connectedAs = null;
        try {
            Map<String, String> plainCreds = encryptionService.decryptMap(credential.getCredentials());
            List<McpToolDescriptor> tools = mcpToolDiscoveryService.listTools(credential, plainCreds);
            result = ConnectionStatus.ACTIVE;
            connectedAs = tools.size() + " tools available";
        } catch (Exception e) {
            log.error("MCP credential verification failed: UNAVAILABLE");
            result = ConnectionStatus.ERROR;
        }

        return persistVerification(credential, result, connectedAs);
    }

    private IntegrationCredential persistVerification(IntegrationCredential expected, ConnectionStatus status, String connectedAs) {
        ObjectId actor = requireTenantManagement(expected);
        return maskCredentials(requireChanged(mutations.verify(expected, status, connectedAs, actor.toHexString())));
    }

    public List<McpToolDescriptor> listMcpTools(@NonNull String id) {
        IntegrationCredential credential = requireTenantCredential(id);
        requireMcpServerCredential(credential);
        requireMcpDiscoveryAvailable(credential);
        Map<String, String> plainCreds = encryptionService.decryptMap(credential.getCredentials());
        return mcpToolDiscoveryService.listTools(credential, plainCreds);
    }

    private void requireMcpDiscoveryAvailable(IntegrationCredential credential) {
        if (authProperties.getMode() != AuthMode.DEMO) {
            throw new CredentialMutationRejected(CredentialMutationRejected.Reason.UNAVAILABLE);
        }
        validateMcpFields(credential);
        if (credential.getMcpTransport() != McpTransport.STDIO) {
            OutboundUrlGuard.requireAllowed(credential.getMcpServerUrl(), securityProperties.isAllowPrivateOutbound());
        }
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
        if (!safeMcpUri(uri) || !safeMcpPath(credential.getMcpEndpointPath())) {
            throw new ValidationException("MCP destinations cannot contain credentials, queries, fragments or an absolute endpoint path.");
        }
    }

    private static boolean safeMcpUri(URI uri) {
        return uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawQuery() == null
                && uri.getRawFragment() == null && ("https".equalsIgnoreCase(uri.getScheme())
                    || "http".equalsIgnoreCase(uri.getScheme()));
    }

    private static boolean safeMcpPath(String path) {
        if (path == null || !path.startsWith("/") || path.startsWith("//")) return false;
        try {
            URI uri = URI.create(path);
            return !uri.isAbsolute() && uri.getRawAuthority() == null && uri.getRawQuery() == null
                    && uri.getRawFragment() == null && path.equals(uri.normalize().getRawPath());
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static String safeMcpUrlForResponse(String value) {
        if (value == null) return null;
        try {
            return safeMcpUri(URI.create(value.trim())) ? value : null;
        } catch (IllegalArgumentException invalid) {
            return null;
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
        masked.setMcpServerUrl(safeMcpUrlForResponse(original.getMcpServerUrl()));
        masked.setMcpEndpointPath(safeMcpPath(original.getMcpEndpointPath()) ? original.getMcpEndpointPath() : null);
        masked.setMcpTransport(original.getMcpTransport());
        if (AuthContext.isPlatformAdmin()) {
            masked.setMcpStdioCommand(original.getMcpStdioCommand());
            masked.setMcpStdioArgs(original.getMcpStdioArgs());
        }

        if (original.getCredentials() != null) {
            Map<String, String> maskedMap = new HashMap<>();
            original.getCredentials().keySet().forEach(k -> maskedMap.put(k, "********"));
            masked.setCredentials(maskedMap);
        }
        return masked;
    }
}
