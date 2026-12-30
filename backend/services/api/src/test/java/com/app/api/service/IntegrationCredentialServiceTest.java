package com.app.api.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.app.common.connector.ConnectorAuthType;
import com.app.common.connector.ConnectorManifest;
import com.app.common.connector.VerifyAction;
import com.app.common.constant.IntegrationCredentialTypes;
import com.app.common.entity.ConnectionStatus;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.entity.IntegrationCredential;
import com.app.common.entity.McpTransport;
import com.app.crypto.util.EncryptionService;
import com.app.api.service.mcp.McpSettingsService;
import com.app.capability.mcp.api.McpToolDiscoveryService;
import com.app.persistence.connector.ConnectorRegistry;
import com.app.persistence.repository.IntegrationCredentialRepository;
import org.bson.types.ObjectId;
import com.app.api.context.AuthContext;
import com.app.common.entity.CredentialScope;
import com.app.common.exception.AccessDeniedException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.slf4j.LoggerFactory;
import java.nio.charset.StandardCharsets;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

// Should read the rules before creating/updating the test files
@ExtendWith(MockitoExtension.class)
public class IntegrationCredentialServiceTest {

    @Mock
    private IntegrationCredentialRepository repository;

    @Mock
    private EncryptionService encryptionService;

    @Mock
    private ConnectorRegistry connectorRegistry;

    @Mock
    private RestTemplate restTemplate;

    @Mock
    private McpToolDiscoveryService mcpToolDiscoveryService;

    @Mock
    private McpSettingsService mcpSettingsService;

    @Mock
    private com.app.capability.mcp.api.McpStdioPolicy mcpStdioPolicy;

    @Mock
    private com.app.api.config.properties.WorkflowSecurityProperties securityProperties;

    @Mock
    private com.app.api.service.organization.OrganizationAccess organizationAccess;

    @InjectMocks
    private IntegrationCredentialService service;

    private IntegrationCredential credential;

    @BeforeEach
    void setUp() {
        lenient().when(organizationAccess.requireOrganizationId()).thenReturn("platform-admin-org");

        credential = new IntegrationCredential();
        credential.setId("cred-123");
        credential.setOrganizationId("platform-admin-org");
        credential.setName("Test Cred");
        credential.setType("SMTP");
        credential.setCredentialScope(CredentialScope.ORG_SHARED);
        
        Map<String, String> creds = new HashMap<>();
        creds.put("password", "secret123");
        credential.setCredentials(creds);
    }

    @Test
    void createCredential_shouldEncryptCredentialsAndReturnMasked() {
        when(encryptionService.encryptMap(anyMap())).thenAnswer(inv -> {
            Map<String, String> original = inv.getArgument(0);
            Map<String, String> encrypted = new HashMap<>();
            original.forEach((k, v) -> encrypted.put(k, "enc_" + v));
            return encrypted;
        });
        
        when(repository.save(any(IntegrationCredential.class))).thenAnswer(inv -> inv.getArgument(0));

        IntegrationCredential result = service.createCredential(credential);

        assertNotNull(result.getId());
        assertEquals("platform-admin-org", result.getOrganizationId());
        
        // Ensure result is masked
        assertNotNull(result.getCredentials());
        assertEquals("********", result.getCredentials().get("password"));
        
        verify(encryptionService).encryptMap(anyMap());
        verify(repository).save(any(IntegrationCredential.class));
    }

    @Test
    void updateCredential_shouldEncryptOnlyUnmaskedFields() {
        IntegrationCredential existing = new IntegrationCredential();
        existing.setId("cred-123");
        existing.setOrganizationId("platform-admin-org");
        existing.setCredentialScope(CredentialScope.ORG_SHARED);
        existing.setName("Old Name");
        
        Map<String, String> existingCreds = new HashMap<>();
        existingCreds.put("password", "enc_secret");
        existingCreds.put("host", "enc_host");
        existing.setCredentials(existingCreds);
        
        when(repository.findById("cred-123")).thenReturn(Optional.of(existing));
        when(repository.save(any(IntegrationCredential.class))).thenAnswer(inv -> inv.getArgument(0));
        when(encryptionService.encrypt("new_secret")).thenReturn("enc_new_secret");

        IntegrationCredential updateReq = new IntegrationCredential();
        updateReq.setName("New Name");
        Map<String, String> updatedCreds = new HashMap<>();
        updatedCreds.put("password", "new_secret"); // Changed
        updatedCreds.put("host", "********"); // Unchanged
        updateReq.setCredentials(updatedCreds);

        IntegrationCredential result = service.updateCredential("cred-123", updateReq);

        assertEquals("New Name", result.getName());
        assertEquals("********", result.getCredentials().get("password"));
        assertEquals("********", result.getCredentials().get("host"));
        
        // Verify what was actually saved
        verify(repository).save(argThat(c -> {
            return c.getCredentials().get("password").equals("enc_new_secret") &&
                   c.getCredentials().get("host").equals("enc_host");
        }));
    }

    @Test
    void getAllCredentials_shouldReturnMaskedList() {
        credential.setOrganizationId("platform-admin-org");
        when(repository.findByOrganizationId("platform-admin-org")).thenReturn(List.of(credential));
        
        List<IntegrationCredential> results = service.getAllCredentials();
        
        assertEquals(1, results.size());
        assertEquals("********", results.get(0).getCredentials().get("password"));
    }

    @Test
    void deleteCredential_shouldDeleteIfExists() {
        when(repository.findById("cred-123")).thenReturn(Optional.of(credential));
        
        service.deleteCredential("cred-123");
        
        verify(repository).delete(credential);
    }

    @Test
    void createCredential_shouldRejectMcpServerWithoutUrl() {
        IntegrationCredential mcpCredential = new IntegrationCredential();
        mcpCredential.setName("MCP");
        mcpCredential.setType(IntegrationCredentialTypes.MCP_SERVER);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.createCredential(mcpCredential));

        assertEquals("MCP server URL is required", ex.getMessage());
    }

    @Test
    void createCredential_shouldRejectInvalidMcpServerUrl() {
        IntegrationCredential mcpCredential = new IntegrationCredential();
        mcpCredential.setName("MCP");
        mcpCredential.setType(IntegrationCredentialTypes.MCP_SERVER);
        mcpCredential.setMcpServerUrl("ftp://bad.example.com");

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.createCredential(mcpCredential));

        assertEquals("MCP server URL must use http or https", ex.getMessage());
    }

    @Test
    void createCredential_shouldApplyMcpDefaults() {
        IntegrationCredential mcpCredential = new IntegrationCredential();
        mcpCredential.setName("MCP");
        mcpCredential.setType(IntegrationCredentialTypes.MCP_SERVER);
        mcpCredential.setMcpServerUrl("https://mcp.example.com");

        when(repository.save(any(IntegrationCredential.class))).thenAnswer(inv -> inv.getArgument(0));

        IntegrationCredential result = service.createCredential(mcpCredential);

        assertEquals("/mcp", result.getMcpEndpointPath());
        assertEquals(McpTransport.STREAMABLE_HTTP, result.getMcpTransport());
    }

    @Test
    void createCredential_shouldRejectStdioWhenPolicyDenies() {
        IntegrationCredential mcpCredential = new IntegrationCredential();
        mcpCredential.setName("MCP Stdio");
        mcpCredential.setType(IntegrationCredentialTypes.MCP_SERVER);
        mcpCredential.setMcpTransport(McpTransport.STDIO);
        mcpCredential.setMcpStdioCommand("npx");

        when(mcpStdioPolicy.isStdioPermitted()).thenReturn(false);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.createCredential(mcpCredential));

        assertTrue(ex.getMessage().startsWith("STDIO transport is not permitted"));
        verify(repository, never()).save(any(IntegrationCredential.class));
    }

    @Test
    void createCredential_shouldAcceptStdioWhenPolicyPermits() {
        IntegrationCredential mcpCredential = new IntegrationCredential();
        mcpCredential.setName("MCP Stdio");
        mcpCredential.setType(IntegrationCredentialTypes.MCP_SERVER);
        mcpCredential.setMcpTransport(McpTransport.STDIO);
        mcpCredential.setMcpStdioCommand("npx");
        mcpCredential.setMcpStdioArgs(List.of("-y", "@modelcontextprotocol/server-everything"));

        when(mcpStdioPolicy.isStdioPermitted()).thenReturn(true);
        when(repository.save(any(IntegrationCredential.class))).thenAnswer(inv -> inv.getArgument(0));

        IntegrationCredential result = service.createCredential(mcpCredential);

        assertEquals("npx", result.getMcpStdioCommand());
        assertEquals(List.of("-y", "@modelcontextprotocol/server-everything"), result.getMcpStdioArgs());
    }

    @AfterEach
    void clearAuthContext() {
        AuthContext.clear();
    }

    @Test
    void createCredential_memberCannotCreatePlatformScopedCredential() {
        AuthContext.set(new ObjectId(), "session-1", false);
        credential.setCredentialScope(CredentialScope.PLATFORM);

        assertThrows(AccessDeniedException.class, () -> service.createCredential(credential));

        verify(repository, never()).save(any(IntegrationCredential.class));
    }

    @Test
    void createCredential_platformAdminCanCreatePlatformScopedCredential() {
        AuthContext.set(new ObjectId(), "session-1", true);
        credential.setCredentialScope(CredentialScope.PLATFORM);
        credential.setCredentials(null);
        when(repository.save(any(IntegrationCredential.class))).thenAnswer(inv -> inv.getArgument(0));

        IntegrationCredential result = service.createCredential(credential);

        assertNull(result.getOrganizationId());
        assertEquals(CredentialScope.PLATFORM, result.getCredentialScope());
    }

    @Test
    void deleteCredential_otherMembersPersonalCredentialIsNotFound() {
        IntegrationCredential personal = personalCredentialOwnedBy("owner-user");
        AuthContext.set(new ObjectId(), "session-1", false);
        when(repository.findById("cred-123")).thenReturn(Optional.of(personal));

        assertThrows(ResourceNotFoundException.class, () -> service.deleteCredential("cred-123"));

        verify(repository, never()).delete(any(IntegrationCredential.class));
    }

    @Test
    void deleteCredential_ownerCanDeleteOwnPersonalCredential() {
        ObjectId owner = new ObjectId();
        IntegrationCredential personal = personalCredentialOwnedBy(owner.toHexString());
        AuthContext.set(owner, "session-1", false);
        when(repository.findById("cred-123")).thenReturn(Optional.of(personal));

        service.deleteCredential("cred-123");

        verify(repository).delete(personal);
    }

    @Test
    void getAllCredentials_hidesOtherMembersPersonalCredentials() {
        ObjectId me = new ObjectId();
        AuthContext.set(me, "session-1", false);
        IntegrationCredential shared = new IntegrationCredential();
        shared.setId("shared-1");
        shared.setCredentialScope(CredentialScope.ORG_SHARED);
        IntegrationCredential mine = personalCredentialOwnedBy(me.toHexString());
        mine.setId("mine-1");
        IntegrationCredential theirs = personalCredentialOwnedBy("someone-else");
        theirs.setId("theirs-1");
        when(repository.findByOrganizationId("platform-admin-org")).thenReturn(List.of(shared, mine, theirs));

        List<IntegrationCredential> results = service.getAllCredentials();

        assertEquals(List.of("shared-1", "mine-1"), results.stream().map(IntegrationCredential::getId).toList());
    }

    @Test
    void createCredential_personalCredentialIsOwnedByCallerNotByRequestBody() {
        ObjectId caller = new ObjectId();
        AuthContext.set(caller, "session-1", false);
        credential.setCredentialScope(CredentialScope.PERSONAL);
        credential.setUserId("someone-else");
        when(repository.save(any(IntegrationCredential.class))).thenAnswer(inv -> inv.getArgument(0));

        IntegrationCredential result = service.createCredential(credential);

        assertEquals(caller.toHexString(), result.getUserId());
    }

    @Test
    void verifyConnection_refusesPrivateBaseUrlBeforeAnyCredentialIsSent() {
        credential.setConnectorId("svc");
        credential.setCredentialScope(CredentialScope.ORG_SHARED);
        ConnectorManifest manifest = new ConnectorManifest();
        manifest.setConnectorId("svc");
        manifest.setBaseUrl("http://169.254.169.254");
        VerifyAction verifyAction = new VerifyAction();
        verifyAction.setMethod("GET");
        verifyAction.setPath("/v1/me");
        manifest.setVerifyAction(verifyAction);

        when(repository.findById("cred-123")).thenReturn(Optional.of(credential));
        when(connectorRegistry.findById("svc")).thenReturn(Optional.of(manifest));
        when(repository.save(any(IntegrationCredential.class))).thenAnswer(inv -> inv.getArgument(0));

        IntegrationCredential result = service.verifyConnection("cred-123");

        assertEquals(ConnectionStatus.ERROR, result.getConnectionStatus());
        verifyNoInteractions(restTemplate);
    }

    @Test
    void verifyConnection_provider4xxKeepsRevokedStatusWithoutLoggingEcho() {
        assertHttpVerificationFailure(HttpStatus.UNAUTHORIZED, ConnectionStatus.REVOKED,
                HttpClientErrorException.create(HttpStatus.UNAUTHORIZED, "synthetic confidential status",
                        new HttpHeaders(), "synthetic confidential body".getBytes(StandardCharsets.UTF_8),
                        StandardCharsets.UTF_8));
    }

    @Test
    void verifyConnection_provider5xxKeepsErrorStatusWithoutLoggingEcho() {
        assertHttpVerificationFailure(HttpStatus.BAD_GATEWAY, ConnectionStatus.ERROR,
                HttpServerErrorException.create(HttpStatus.BAD_GATEWAY, "synthetic confidential status",
                        new HttpHeaders(), "synthetic confidential body".getBytes(StandardCharsets.UTF_8),
                        StandardCharsets.UTF_8));
    }

    @Test
    void verifyConnection_successPreservesMaskedResponse() {
        prepareVerification();
        when(restTemplate.exchange(eq("http://127.0.0.1/v1/me"), eq(HttpMethod.GET),
                any(HttpEntity.class), eq(String.class))).thenReturn(ResponseEntity.ok("synthetic private response"));
        IntegrationCredential result = service.verifyConnection("cred-123");
        assertEquals(ConnectionStatus.ACTIVE, result.getConnectionStatus());
        assertEquals("Verified Account", result.getConnectedAs());
        assertEquals("********", result.getCredentials().get("password"));
        assertEquals("secret123", credential.getCredentials().get("password"));
    }

    @Test
    void verifyMcpConnection_nestedFailureDoesNotLogRawCauseOrCredentialId() {
        credential.setType(IntegrationCredentialTypes.MCP_SERVER);
        when(repository.findById("cred-123")).thenReturn(Optional.of(credential));
        when(repository.save(any(IntegrationCredential.class))).thenAnswer(inv -> inv.getArgument(0));
        Map<String, String> decrypted = Map.of("password", "synthetic confidential credential");
        when(encryptionService.decryptMap(credential.getCredentials())).thenReturn(decrypted);
        when(mcpToolDiscoveryService.listTools(credential, decrypted)).thenThrow(
                new RuntimeException("synthetic confidential endpoint",
                        new IllegalStateException("synthetic confidential credential")));

        Logger logger = (Logger) LoggerFactory.getLogger(IntegrationCredentialService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            IntegrationCredential result = service.verifyMcpConnection("cred-123");
            assertEquals(ConnectionStatus.ERROR, result.getConnectionStatus());
            assertNull(result.getConnectedAs());
            assertEquals("********", result.getCredentials().get("password"));
            assertSafeDiagnostic(appender, "MCP credential verification failed: UNAVAILABLE");
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private void assertHttpVerificationFailure(HttpStatus status, ConnectionStatus expected,
                                               RuntimeException upstream) {
        prepareVerification();
        when(restTemplate.exchange(eq("http://127.0.0.1/v1/me"), eq(HttpMethod.GET),
                any(HttpEntity.class), eq(String.class))).thenThrow(upstream);

        Logger logger = (Logger) LoggerFactory.getLogger(IntegrationCredentialService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            IntegrationCredential result = service.verifyConnection("cred-123");
            assertEquals(expected, result.getConnectionStatus());
            assertEquals("********", result.getCredentials().get("password"));
            assertSafeDiagnostic(appender, "Credential verification failed: HTTP " + status.value());
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private void prepareVerification() {
        credential.setConnectorId("svc");
        ConnectorManifest manifest = new ConnectorManifest();
        manifest.setConnectorId("svc");
        manifest.setBaseUrl("http://127.0.0.1");
        manifest.setAuthType(ConnectorAuthType.NONE);
        VerifyAction action = new VerifyAction();
        action.setMethod("GET");
        action.setPath("/v1/me");
        manifest.setVerifyAction(action);
        when(securityProperties.isAllowPrivateOutbound()).thenReturn(true);
        when(repository.findById("cred-123")).thenReturn(Optional.of(credential));
        when(connectorRegistry.findById("svc")).thenReturn(Optional.of(manifest));
        when(encryptionService.decryptMap(credential.getCredentials())).thenReturn(
                Map.of("password", "synthetic confidential credential"));
        when(repository.save(any(IntegrationCredential.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    private static void assertSafeDiagnostic(ListAppender<ILoggingEvent> appender, String expected) {
        assertEquals(1, appender.list.size());
        ILoggingEvent event = appender.list.get(0);
        assertEquals(expected, event.getFormattedMessage());
        assertNull(event.getThrowableProxy());
    }

    private static IntegrationCredential personalCredentialOwnedBy(String userId) {
        IntegrationCredential personal = new IntegrationCredential();
        personal.setId("cred-123");
        personal.setOrganizationId("platform-admin-org");
        personal.setUserId(userId);
        personal.setCredentialScope(CredentialScope.PERSONAL);
        personal.setCredentials(new HashMap<>());
        return personal;
    }
}
