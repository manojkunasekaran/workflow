package com.app.api.service;

import com.app.common.connector.ConnectorManifest;
import com.app.common.connector.ConnectorScope;
import com.app.common.exception.ResourceNotFoundException;
import com.app.persistence.connector.ConnectorRegistry;
import com.app.persistence.entity.ConnectorManifestEntity;
import com.app.persistence.repository.ConnectorManifestRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.env.Environment;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
public class ConnectorServiceTest {

    @Mock
    private ObjectMapper objectMapper;

    @Mock
    private ConnectorManifestRepository repository;

    @Mock
    private Environment environment;

    @InjectMocks
    private ConnectorRegistry connectorRegistry;

    private ConnectorManifestEntity systemEntity;
    private ConnectorManifestEntity tenantEntity;

    @BeforeEach
    void setUp() {
        systemEntity = new ConnectorManifestEntity();
        systemEntity.setId("sys-id");
        systemEntity.setConnectorId("jira");
        systemEntity.setScope(ConnectorScope.SYSTEM);
        systemEntity.setEnabled(true);

        tenantEntity = new ConnectorManifestEntity();
        tenantEntity.setId("ten-id");
        tenantEntity.setConnectorId("jira");
        tenantEntity.setScope(ConnectorScope.ORGANIZATION);
        tenantEntity.setOrganizationId("org-1");
        tenantEntity.setEnabled(true);
    }

    @Test
    void testFindById_SystemScopeFallback() {
        when(repository.findByConnectorIdAndScopeAndOrganizationId("jira", ConnectorScope.SYSTEM, null))
                .thenReturn(Optional.of(systemEntity));

        Optional<ConnectorManifest> result = connectorRegistry.findById("jira");

        assertTrue(result.isPresent());
        assertEquals(ConnectorScope.SYSTEM, result.get().getScope());
    }

    @Test
    void testFindById_TenantScopeOverride() {
        when(repository.findByConnectorIdAndScopeAndOrganizationId("jira", ConnectorScope.ORGANIZATION, "org-1"))
                .thenReturn(Optional.of(tenantEntity));

        Optional<ConnectorManifest> result = connectorRegistry.findById("jira", "org-1");

        assertTrue(result.isPresent());
        assertEquals(ConnectorScope.ORGANIZATION, result.get().getScope());
        assertEquals("org-1", result.get().getOrganizationId());
    }

    @Test
    void testFindById_TenantDisabledFallbackToSystem() {
        tenantEntity.setEnabled(false);
        when(repository.findByConnectorIdAndScopeAndOrganizationId("jira", ConnectorScope.ORGANIZATION, "org-1"))
                .thenReturn(Optional.of(tenantEntity));
        when(repository.findByConnectorIdAndScopeAndOrganizationId("jira", ConnectorScope.SYSTEM, null))
                .thenReturn(Optional.of(systemEntity));

        Optional<ConnectorManifest> result = connectorRegistry.findById("jira", "org-1");

        assertTrue(result.isPresent());
        assertEquals(ConnectorScope.SYSTEM, result.get().getScope());
    }

    @Test
    void testFindById_NotFound() {
        when(repository.findByConnectorIdAndScopeAndOrganizationId("unknown", ConnectorScope.SYSTEM, null))
                .thenReturn(Optional.empty());

        Optional<ConnectorManifest> result = connectorRegistry.findById("unknown");

        assertFalse(result.isPresent());
    }

    @Test
    void testListAll_Global() {
        when(repository.findAll()).thenReturn(Arrays.asList(systemEntity, tenantEntity));

        List<ConnectorManifest> result = connectorRegistry.listAll();

        assertEquals(2, result.size());
    }

    @Test
    void testListAll_WithOrgMerge() {
        when(repository.findByScope(ConnectorScope.SYSTEM)).thenReturn(Collections.singletonList(systemEntity));
        when(repository.findByOrganizationId("org-1")).thenReturn(Collections.singletonList(tenantEntity));

        List<ConnectorManifest> result = connectorRegistry.listAll("org-1");

        assertEquals(1, result.size());
        assertEquals(ConnectorScope.ORGANIZATION, result.get(0).getScope());
    }

    @Test
    void testListAll_WithOrgMerge_DifferentConnectors() {
        systemEntity.setConnectorId("slack");
        when(repository.findByScope(ConnectorScope.SYSTEM)).thenReturn(Collections.singletonList(systemEntity));
        when(repository.findByOrganizationId("org-1")).thenReturn(Collections.singletonList(tenantEntity));

        List<ConnectorManifest> result = connectorRegistry.listAll("org-1");

        assertEquals(2, result.size());
    }

    @Test
    void testSave_NewEntity() {
        ConnectorManifest manifest = new ConnectorManifest();
        manifest.setConnectorId("custom");
        manifest.setOrganizationId("org-1");

        when(repository.save(any(ConnectorManifestEntity.class))).thenAnswer(i -> {
            ConnectorManifestEntity e = i.getArgument(0);
            e.setId("new-id");
            return e;
        });

        ConnectorManifest result = connectorRegistry.save(manifest);

        assertNotNull(result.getId());
        assertEquals("new-id", result.getId());
        assertEquals(ConnectorScope.ORGANIZATION, result.getScope());
        verify(repository).save(any(ConnectorManifestEntity.class));
    }

    @Test
    void testSave_UpdateExisting() {
        ConnectorManifest manifest = new ConnectorManifest();
        manifest.setId("ten-id");
        manifest.setConnectorId("jira");
        manifest.setOrganizationId("org-1");

        when(repository.findById("ten-id")).thenReturn(Optional.of(tenantEntity));
        when(repository.save(any(ConnectorManifestEntity.class))).thenReturn(tenantEntity);

        ConnectorManifest result = connectorRegistry.save(manifest);

        assertEquals("ten-id", result.getId());
        verify(repository).findById("ten-id");
    }

    @Test
    void testSave_UpdateNonExistent_ThrowsException() {
        ConnectorManifest manifest = new ConnectorManifest();
        manifest.setId("invalid-id");

        when(repository.findById("invalid-id")).thenReturn(Optional.empty());

        assertThrows(IllegalArgumentException.class, () -> connectorRegistry.save(manifest));
    }

    @Test
    void testCreateOrganizationConnector_ignoresClientSuppliedIdAndOwnership() {
        ConnectorManifest manifest = new ConnectorManifest();
        manifest.setId("sys-id");
        manifest.setConnectorId("custom");
        manifest.setScope(ConnectorScope.SYSTEM);
        manifest.setOrganizationId("other-org");

        when(repository.findByConnectorIdAndScopeAndOrganizationId("custom", ConnectorScope.ORGANIZATION, "org-1"))
                .thenReturn(Optional.empty());
        when(repository.save(any(ConnectorManifestEntity.class))).thenAnswer(i -> i.getArgument(0));

        ConnectorManifest result = connectorRegistry.createOrganizationConnector(manifest, "org-1");

        ArgumentCaptor<ConnectorManifestEntity> captor = ArgumentCaptor.forClass(ConnectorManifestEntity.class);
        verify(repository).save(captor.capture());
        assertNull(captor.getValue().getId());
        assertEquals(ConnectorScope.ORGANIZATION, captor.getValue().getScope());
        assertEquals("org-1", captor.getValue().getOrganizationId());
        assertEquals("org-1", result.getOrganizationId());
        verify(repository, never()).findById(anyString());
    }

    @Test
    void testCreateOrganizationConnector_duplicateConnectorId_isRejected() {
        ConnectorManifest manifest = new ConnectorManifest();
        manifest.setConnectorId("slack");

        when(repository.findByConnectorIdAndScopeAndOrganizationId("slack", ConnectorScope.ORGANIZATION, "org-1"))
                .thenReturn(Optional.of(tenantEntity));

        assertThrows(IllegalArgumentException.class,
                () -> connectorRegistry.createOrganizationConnector(manifest, "org-1"));
        verify(repository, never()).save(any(ConnectorManifestEntity.class));
    }

    @Test
    void testUpdateOrganizationConnector_systemOrOtherOrgRow_isNotFound() {
        // The organization-scoped lookup never returns a SYSTEM row or another organization's row.
        when(repository.findByConnectorIdAndScopeAndOrganizationId("jira", ConnectorScope.ORGANIZATION, "org-2"))
                .thenReturn(Optional.empty());

        ConnectorManifest manifest = new ConnectorManifest();
        manifest.setConnectorId("jira");
        manifest.setDisplayName("Hijacked");

        assertThrows(ResourceNotFoundException.class,
                () -> connectorRegistry.updateOrganizationConnector("jira", manifest, "org-2"));
        verify(repository, never()).findById(anyString());
        verify(repository, never()).save(any(ConnectorManifestEntity.class));
    }

    @Test
    void testUpdateOrganizationConnector_ownRow_updatesContentAndKeepsOwnership() {
        ConnectorManifest manifest = new ConnectorManifest();
        manifest.setId("sys-id");
        manifest.setConnectorId("jira");
        manifest.setScope(ConnectorScope.SYSTEM);
        manifest.setOrganizationId("other-org");
        manifest.setDisplayName("Renamed");

        when(repository.findByConnectorIdAndScopeAndOrganizationId("jira", ConnectorScope.ORGANIZATION, "org-1"))
                .thenReturn(Optional.of(tenantEntity));
        when(repository.save(any(ConnectorManifestEntity.class))).thenAnswer(i -> i.getArgument(0));

        ConnectorManifest result = connectorRegistry.updateOrganizationConnector("jira", manifest, "org-1");

        assertEquals("ten-id", result.getId());
        assertEquals("Renamed", result.getDisplayName());
        assertEquals(ConnectorScope.ORGANIZATION, result.getScope());
        assertEquals("org-1", result.getOrganizationId());
    }

    @Test
    void testDelete() {
        connectorRegistry.delete("some-id");
        verify(repository).deleteById("some-id");
    }
}
