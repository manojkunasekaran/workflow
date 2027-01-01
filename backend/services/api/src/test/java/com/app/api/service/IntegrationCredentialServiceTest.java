package com.app.api.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.app.api.config.AuthProperties;
import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.api.context.AuthContext;
import com.app.api.dto.CredentialWriteRequest;
import com.app.api.exception.CredentialMutationRejected;
import com.app.api.exception.WorkflowSourceWriterUnavailableException;
import com.app.api.service.organization.OrganizationAccess;
import com.app.capability.mcp.api.McpStdioPolicy;
import com.app.capability.mcp.api.McpToolDiscoveryService;
import com.app.common.auth.AuthMode;
import com.app.common.auth.OrganizationRole;
import com.app.common.constant.IntegrationCredentialTypes;
import com.app.common.entity.ConnectionStatus;
import com.app.common.entity.CredentialScope;
import com.app.common.entity.IntegrationCredential;
import com.app.common.entity.McpTransport;
import com.app.common.entity.OrganizationMembership;
import com.app.common.exception.AccessDeniedException;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.exception.UnauthorizedException;
import com.app.common.exception.ValidationException;
import com.app.crypto.util.EncryptionService;
import com.app.persistence.repository.CredentialMutationStore;
import com.app.persistence.repository.IntegrationCredentialRepository;
import com.app.persistence.repository.OrganizationMembershipRepository;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class IntegrationCredentialServiceTest {
    private static final ObjectId ACTOR = new ObjectId("000000000000000000000001");
    private static final String ORG = "org-a";
    private static final String ID = "credential-1";
    private static final String FOREIGN_ID = "org-b-credential";

    @Mock private IntegrationCredentialRepository repository;
    @Mock private EncryptionService encryptionService;
    @Mock private McpToolDiscoveryService mcpToolDiscoveryService;
    @Mock private OrganizationAccess organizationAccess;
    @Mock private McpStdioPolicy mcpStdioPolicy;
    @Mock private WorkflowSecurityProperties securityProperties;
    @Mock private CredentialMutationStore mutations;
    @Mock private OrganizationMembershipRepository memberships;
    @Mock private WorkflowSourceWriteGuard sourceWriteGuard;
    @Spy private AuthProperties authProperties = new AuthProperties();
    @InjectMocks private IntegrationCredentialService service;

    @BeforeEach
    void start() {
        AuthContext.set(ACTOR, "authenticated-session", false);
        authProperties.setMode(AuthMode.DEMO);
        lenient().when(organizationAccess.requireOrganizationId()).thenReturn(ORG);
        role(OrganizationRole.MEMBER);
    }

    @AfterEach
    void clearAuth() {
        AuthContext.clear();
    }

    @Test
    void memberCanReadMaskedSharedCredentialButCannotCreateEditDeleteOrVerifyIt() {
        IntegrationCredential credential = shared();
        scoped(credential);
        assertEquals("********", service.getCredentialById(ID).orElseThrow().getCredentials().get("password"));

        assertThrows(AccessDeniedException.class, () -> service.createCredential(write(credential)));
        assertThrows(AccessDeniedException.class, () -> service.updateCredential(ID, write(credential)));
        assertThrows(AccessDeniedException.class, () -> service.deleteCredential(ID));
        assertThrows(AccessDeniedException.class, () -> service.verifyConnection(ID));
        assertThrows(AccessDeniedException.class, () -> service.verifyMcpConnection(ID));

        verifyNoInteractions(encryptionService, mutations, mcpToolDiscoveryService);
        verify(repository, never()).insert(any(IntegrationCredential.class));
        verify(repository, never()).findById(anyString());
    }

    @Test
    void platformFlagDoesNotSubstituteForExactOrganizationAdminOrPersonalOwnership() {
        AuthContext.set(ACTOR, "authenticated-session", true);
        scoped(shared());
        assertThrows(AccessDeniedException.class, () -> service.updateCredential(ID, write(shared())));
        IntegrationCredential other = personal();
        other.setUserId("other-user");
        scoped(other);
        assertThrows(ResourceNotFoundException.class, () -> service.deleteCredential(ID));
        assertThrows(ResourceNotFoundException.class, () -> service.updatePlatformCredential(ID, write(other)));
        verifyNoInteractions(mutations);
    }

    @Test
    void oauthOrganizationAdminCannotUseUncoordinatedLegacySharedMutations() {
        role(OrganizationRole.ORGANIZATION_ADMIN);
        authProperties.setMode(AuthMode.OAUTH);
        scoped(shared());
        assertEquals(CredentialMutationRejected.Reason.UNAVAILABLE,
                assertThrows(CredentialMutationRejected.class,
                        () -> service.createCredential(write(shared()))).reason());
        assertThrows(CredentialMutationRejected.class, () -> service.updateCredential(ID, write(shared())));
        assertThrows(CredentialMutationRejected.class, () -> service.deleteCredential(ID));
        assertThrows(CredentialMutationRejected.class, () -> service.verifyConnection(ID));
        verifyNoInteractions(encryptionService, mutations);
    }

    @Test
    void signedInPersonalByokCreateAssignsIdScopeOwnerAndDoesNotEchoSecret() {
        authProperties.setMode(AuthMode.OAUTH);
        IntegrationCredential submitted = personal();
        submitted.setUserId("someone-else");
        submitted.setOrganizationId("foreign-org");
        when(encryptionService.encryptMap(Map.of("password", "ciphertext"))).thenReturn(Map.of("password", "stored"));
        when(repository.insert(any(IntegrationCredential.class))).thenAnswer(call -> {
            IntegrationCredential toInsert = call.getArgument(0);
            assertEquals(Map.of("password", "stored"), toInsert.getCredentials());
            assertNotNull(toInsert.getWriteRevision());
            return toInsert;
        });

        IntegrationCredential result = service.createCredential(write(submitted));

        assertEquals(UUID.fromString(result.getId()).toString(), result.getId());
        assertEquals(ORG, result.getOrganizationId());
        assertEquals(ACTOR.toHexString(), result.getUserId());
        assertEquals(Map.of("password", "********"), result.getCredentials());
        assertNull(result.getWriteRevision());
        verify(repository, never()).save(any(IntegrationCredential.class));
    }

    @Test
    void sharedCreateIsInsertOnlyForExactDemoAdminAndDuplicateNeverOverwrites() {
        role(OrganizationRole.ORGANIZATION_ADMIN);
        when(encryptionService.encryptMap(anyMap())).thenReturn(Map.of("password", "stored"));
        when(repository.insert(any(IntegrationCredential.class)))
                .thenThrow(new DuplicateKeyException("synthetic private database metadata"));
        CredentialMutationRejected rejected = assertThrows(CredentialMutationRejected.class,
                () -> service.createCredential(write(shared())));
        assertEquals(CredentialMutationRejected.Reason.CONFLICT, rejected.reason());
        assertFalse(rejected.getMessage().contains("private"));
        verify(repository).insert(argThat((IntegrationCredential candidate) ->
                ORG.equals(candidate.getOrganizationId()) && candidate.getCredentialScope() == CredentialScope.ORG_SHARED
                        && candidate.getUserId() == null && candidate.getId() != null));
        verify(repository, never()).save(any(IntegrationCredential.class));
    }

    @Test
    void rejectsCallerSuppliedCrossTenantIdAndBlankIdsBeforeAnyPersistence() {
        for (String supplied : List.of(FOREIGN_ID, "", " ", "../credential")) {
            CredentialWriteRequest request = new CredentialWriteRequest(supplied, "new", "SMTP", null,
                    CredentialScope.PERSONAL, Map.of(), null, null, null, null, null);
            assertThrows(ValidationException.class, () -> service.createCredential(request));
            AuthContext.set(ACTOR, "authenticated-session", true);
            assertThrows(ValidationException.class, () -> service.createPlatformCredential(request));
        }
        verifyNoInteractions(repository, mutations, encryptionService);
    }

    @Test
    void foreignTenantLookupNeverFallsBackToGlobalId() {
        assertThrows(ResourceNotFoundException.class, () -> service.updateCredential(FOREIGN_ID, write(personal())));
        assertThrows(ResourceNotFoundException.class, () -> service.deleteCredential(FOREIGN_ID));
        assertTrue(service.getCredentialById(FOREIGN_ID).isEmpty());
        verify(repository, times(3)).findByIdAndOrganizationId(FOREIGN_ID, ORG);
        verify(repository, never()).findById(anyString());
        verifyNoInteractions(mutations, encryptionService);
    }

    @Test
    void memberSignedOutOrMembershipRemovedCannotUseLegacyWrites() {
        scoped(personal());
        AuthContext.clear();
        assertThrows(UnauthorizedException.class, () -> service.updateCredential(ID, write(personal())));
        AuthContext.set(ACTOR, "authenticated-session", false);
        when(memberships.findByUserIdAndOrganizationId(ACTOR, ORG)).thenReturn(Optional.empty());
        assertThrows(AccessDeniedException.class, () -> service.updateCredential(ID, write(personal())));
        verifyNoInteractions(mutations, encryptionService);
    }

    @Test
    void lateSharedRoleRevocationRejectsPreparedPatch() {
        IntegrationCredential existing = shared();
        scoped(existing);
        var admin = Optional.of(membership(OrganizationRole.ORGANIZATION_ADMIN));
        var member = Optional.of(membership(OrganizationRole.MEMBER));
        when(memberships.findByUserIdAndOrganizationId(ACTOR, ORG)).thenReturn(admin, admin, member);
        assertThrows(AccessDeniedException.class, () -> service.updateCredential(ID, write(existing)));
        verifyNoInteractions(mutations);
    }

    @Test
    void updateOnlyEncryptsSubmittedUnmaskedFieldsAndUsesScopedCas() {
        role(OrganizationRole.ORGANIZATION_ADMIN);
        IntegrationCredential existing = shared();
        existing.setName("Old Name");
        existing.setCredentials(Map.of("password", "old", "host", "kept"));
        scoped(existing);
        when(encryptionService.encrypt("new_secret")).thenReturn("new");
        Map<String, String> expected = Map.of("password", "new", "host", "kept");
        IntegrationCredential saved = shared();
        saved.setName("New Name");
        saved.setCredentials(expected);
        when(mutations.edit(existing, "New Name", expected, true, ACTOR.toHexString()))
                .thenReturn(Optional.of(saved));
        var request = new CredentialWriteRequest(null, "New Name", null, null, null,
                Map.of("password", "new_secret", "host", "********"), null, null, null, null, null);

        IntegrationCredential result = service.updateCredential(ID, request);

        assertEquals("New Name", result.getName());
        assertEquals(Map.of("password", "********", "host", "********"), result.getCredentials());
        assertEquals("old", existing.getCredentials().get("password"));
        verify(repository, never()).save(any(IntegrationCredential.class));
    }

    @Test
    void staleEditAndDeleteNeverUpsertOrFallBack() {
        IntegrationCredential existing = personal();
        scoped(existing);
        when(mutations.edit(eq(existing), any(), any(), eq(false), eq(ACTOR.toHexString())))
                .thenReturn(Optional.empty());
        CredentialMutationRejected conflict = assertThrows(CredentialMutationRejected.class,
                () -> service.updateCredential(ID, rename()));
        assertEquals(CredentialMutationRejected.Reason.CONFLICT, conflict.reason());
        assertThrows(CredentialMutationRejected.class, () -> service.deleteCredential(ID));
        verify(mutations).delete(existing);
        verify(repository, never()).save(any(IntegrationCredential.class));
        verify(repository, never()).delete(any(IntegrationCredential.class));
    }

    @Test
    void exactOwnerCanDeleteAndProtectedModeDeniesBeforeMutation() {
        IntegrationCredential existing = personal();
        scoped(existing);
        when(mutations.delete(existing)).thenReturn(true);
        service.deleteCredential(ID);

        doThrow(new WorkflowSourceWriterUnavailableException()).when(sourceWriteGuard).requireLegacyWrites();
        assertThrows(CredentialMutationRejected.class, () -> service.deleteCredential(ID));
        verify(mutations, times(1)).delete(existing);
    }

    @Test
    void oauthIssuedFieldsCannotBeSetThroughGenericJson() {
        var request = new CredentialWriteRequest(null, "manual", "SMTP", null, CredentialScope.PERSONAL,
                Map.of("access_token", "synthetic-manual"), null, null, null, null, null);
        assertThrows(ValidationException.class, () -> service.createCredential(request));
        scoped(personal());
        assertThrows(ValidationException.class, () -> service.updateCredential(ID, request));
        verifyNoInteractions(mutations, encryptionService);
        verify(repository, never()).insert(any(IntegrationCredential.class));
    }

    @Test
    void storedMcpDestinationAndEncryptedHostCannotChangeInPlace() {
        IntegrationCredential existing = personal();
        existing.setType(IntegrationCredentialTypes.MCP_SERVER);
        existing.setMcpServerUrl("https://mcp.example.com");
        scoped(existing);
        var mcpChange = new CredentialWriteRequest(null, null, null, null, null,
                Map.of("password", "********"), "https://different.example.com", null, null, null, null);
        assertThrows(ValidationException.class, () -> service.updateCredential(ID, mcpChange));

        IntegrationCredential database = personal();
        database.setCredentials(Map.of("host", "enc-host", "password", "enc-password"));
        scoped(database);
        var mapChange = new CredentialWriteRequest(null, null, null, null, null,
                Map.of("host", "different.example.com", "password", "********"), null, null, null, null, null);
        assertThrows(ValidationException.class, () -> service.updateCredential(ID, mapChange));
        verifyNoInteractions(mutations, encryptionService);
    }

    @Test
    void mcpCreationRejectsMissingInvalidOrSensitiveDestinationAndRetainsDefaults() {
        IntegrationCredential candidate = personal();
        candidate.setType(IntegrationCredentialTypes.MCP_SERVER);
        candidate.setCredentials(null);
        assertThrows(IllegalArgumentException.class, () -> service.createCredential(write(candidate)));
        candidate.setMcpServerUrl("ftp://mcp.example.com");
        assertThrows(IllegalArgumentException.class, () -> service.createCredential(write(candidate)));
        candidate.setMcpServerUrl("https://mcp.example.com?synthetic=secret");
        assertThrows(ValidationException.class, () -> service.createCredential(write(candidate)));
        candidate.setMcpServerUrl("https://mcp.example.com");
        candidate.setMcpTransport(null);
        candidate.setMcpEndpointPath(null);
        when(repository.insert(any(IntegrationCredential.class))).thenAnswer(call -> call.getArgument(0));

        IntegrationCredential result = service.createCredential(write(candidate));
        assertEquals("/mcp", result.getMcpEndpointPath());
        assertEquals(McpTransport.STREAMABLE_HTTP, result.getMcpTransport());
    }

    @Test
    void mcpStdioRequiresPlatformPolicyAndDoesNotExposeArgsToNonPlatformActor() {
        IntegrationCredential candidate = personal();
        candidate.setType(IntegrationCredentialTypes.MCP_SERVER);
        candidate.setMcpTransport(McpTransport.STDIO);
        candidate.setMcpStdioCommand("approved-tool");
        candidate.setMcpStdioArgs(List.of("synthetic-private-arg"));
        candidate.setCredentials(null);
        assertThrows(IllegalArgumentException.class, () -> service.createCredential(write(candidate)));

        when(mcpStdioPolicy.isStdioPermitted()).thenReturn(true);
        when(repository.insert(any(IntegrationCredential.class))).thenAnswer(call -> {
            IntegrationCredential value = call.getArgument(0);
            assertEquals("approved-tool", value.getMcpStdioCommand());
            return value;
        });
        IntegrationCredential response = service.createCredential(write(candidate));
        assertNull(response.getMcpStdioArgs());
        assertNull(response.getMcpStdioCommand());
    }

    @Test
    void tenantPlatformAndAdminPlatformCredentialBoundariesAreSeparate() {
        var request = new CredentialWriteRequest(null, "platform", "SMTP", null,
                CredentialScope.PLATFORM, null, null, null, null, null, null);
        assertThrows(AccessDeniedException.class, () -> service.createPlatformCredential(request));
        AuthContext.set(ACTOR, "session", true);
        assertThrows(AccessDeniedException.class, () -> service.createCredential(request));
        when(repository.insert(any(IntegrationCredential.class))).thenAnswer(call -> call.getArgument(0));
        IntegrationCredential platform = service.createPlatformCredential(request);
        assertNull(platform.getOrganizationId());
        assertNull(platform.getUserId());
        assertEquals(CredentialScope.PLATFORM, platform.getCredentialScope());
    }

    @Test
    void listHidesOtherOwnersPlatformAndMalformedCrossTenantRows() {
        IntegrationCredential other = personal();
        other.setUserId("someone-else");
        IntegrationCredential foreign = shared();
        foreign.setOrganizationId("org-b");
        IntegrationCredential platform = personal();
        platform.setCredentialScope(CredentialScope.PLATFORM);
        when(repository.findByOrganizationId(ORG)).thenReturn(List.of(shared(), personal(), other, foreign, platform));
        List<IntegrationCredential> result = service.getAllCredentials();
        assertEquals(List.of(CredentialScope.ORG_SHARED, CredentialScope.PERSONAL),
                result.stream().map(IntegrationCredential::getCredentialScope).toList());
        assertEquals("********", result.getFirst().getCredentials().get("password"));
    }

    @Test
    void authorizedOwnerCannotUseUnpinnedGenericVerify() {
        scoped(personal());
        CredentialMutationRejected rejected = assertThrows(CredentialMutationRejected.class, () -> service.verifyConnection(ID));
        assertEquals(CredentialMutationRejected.Reason.UNAVAILABLE, rejected.reason());
        verifyNoInteractions(encryptionService, mutations, mcpToolDiscoveryService);
    }

    @Test
    void oauthMcpDiscoveryAndVerificationCannotContactAnUnpinnedDestination() {
        authProperties.setMode(AuthMode.OAUTH);
        IntegrationCredential existing = personal();
        existing.setType(IntegrationCredentialTypes.MCP_SERVER);
        existing.setMcpServerUrl("https://mcp.example.com");
        scoped(existing);
        assertThrows(CredentialMutationRejected.class, () -> service.verifyMcpConnection(ID));
        assertThrows(CredentialMutationRejected.class, () -> service.listMcpTools(ID));
        verifyNoInteractions(encryptionService, mutations, mcpToolDiscoveryService);
    }

    @Test
    void mcpVerificationNestedFailureLogsOnlySafeDiagnostic() {
        IntegrationCredential existing = personal();
        existing.setType(IntegrationCredentialTypes.MCP_SERVER);
        existing.setMcpServerUrl("http://127.0.0.1");
        when(securityProperties.isAllowPrivateOutbound()).thenReturn(true);
        scoped(existing);
        mockVerificationWrite(existing);
        Map<String, String> decrypted = Map.of("password", "synthetic confidential credential");
        when(encryptionService.decryptMap(existing.getCredentials())).thenReturn(decrypted);
        when(mcpToolDiscoveryService.listTools(existing, decrypted))
                .thenThrow(new IllegalStateException("synthetic confidential endpoint"));
        Logger logger = (Logger) LoggerFactory.getLogger(IntegrationCredentialService.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            assertEquals(ConnectionStatus.ERROR, service.verifyMcpConnection(ID).getConnectionStatus());
            assertEquals(1, logs.list.size());
            assertEquals("MCP credential verification failed: UNAVAILABLE", logs.list.getFirst().getFormattedMessage());
            assertNull(logs.list.getFirst().getThrowableProxy());
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    private void mockVerificationWrite(IntegrationCredential expected) {
        when(mutations.verify(eq(expected), any(ConnectionStatus.class), nullable(String.class), eq(ACTOR.toHexString())))
                .thenAnswer(call -> {
                    IntegrationCredential newRow = personal();
                    newRow.setConnectionStatus(call.getArgument(1));
                    newRow.setConnectedAs(call.getArgument(2));
                    return Optional.of(newRow);
                });
    }

    private void scoped(IntegrationCredential existing) {
        lenient().when(repository.findByIdAndOrganizationId(ID, ORG)).thenReturn(Optional.of(existing));
    }

    private void role(OrganizationRole role) {
        lenient().when(memberships.findByUserIdAndOrganizationId(ACTOR, ORG))
                .thenReturn(Optional.of(membership(role)));
    }

    private static OrganizationMembership membership(OrganizationRole role) {
        OrganizationMembership member = new OrganizationMembership();
        member.setUserId(ACTOR);
        member.setOrganizationId(ORG);
        member.setRole(role);
        return member;
    }

    private static IntegrationCredential personal() {
        IntegrationCredential value = shared();
        value.setCredentialScope(CredentialScope.PERSONAL);
        value.setUserId(ACTOR.toHexString());
        return value;
    }

    private static IntegrationCredential shared() {
        IntegrationCredential value = new IntegrationCredential();
        value.setId(ID);
        value.setOrganizationId(ORG);
        value.setCredentialScope(CredentialScope.ORG_SHARED);
        value.setType("SMTP");
        value.setCredentials(Map.of("password", "ciphertext"));
        return value;
    }

    private static CredentialWriteRequest rename() {
        return new CredentialWriteRequest(null, "Rename", null, null, null, null, null, null, null, null, null);
    }

    private static CredentialWriteRequest write(IntegrationCredential value) {
        return new CredentialWriteRequest(null, value.getName(), value.getType(), value.getConnectorId(),
                value.getCredentialScope(), value.getCredentials(), value.getMcpServerUrl(), value.getMcpEndpointPath(),
                value.getMcpTransport(), value.getMcpStdioCommand(), value.getMcpStdioArgs());
    }
}
