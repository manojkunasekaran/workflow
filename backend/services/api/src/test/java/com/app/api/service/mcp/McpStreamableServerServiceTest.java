package com.app.api.service.mcp;

import com.app.api.context.OrganizationContext;
import com.app.common.model.mcp.McpToolDescriptor;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class McpStreamableServerServiceTest {

    @Mock
    private McpToolCatalogService toolCatalogService;

    @Mock
    private McpToolInvocationService toolInvocationService;

    @Mock
    private McpAuditService mcpAuditService;

    @Mock
    private McpSettingsService mcpSettingsService;

    private HttpServletStreamableServerTransportProvider transportProvider;
    private McpStreamableServerService service;

    @BeforeEach
    void setUp() {
        transportProvider = HttpServletStreamableServerTransportProvider.builder()
                .jsonMapper(McpJsonDefaults.getMapper())
                .mcpEndpoint("/mcp")
                .build();
        service = new McpStreamableServerService(
                transportProvider,
                toolCatalogService,
                toolInvocationService,
                mcpAuditService,
                mcpSettingsService,
                new ObjectMapper());
    }

    @AfterEach
    void tearDown() {
        service.shutdown();
        OrganizationContext.clear();
    }

    @Test
    void refreshTools_usesGlobalAnyServerEnabledAndLoadsAllOrgToolsEvenUnderOtherOrgContext() {
        OrganizationContext.setOrganizationId("org-b-disabled");
        when(mcpSettingsService.isAnyServerEnabled()).thenReturn(true);
        when(toolCatalogService.listGlobalTools()).thenReturn(List.of(
                new McpToolDescriptor("org_a_tool", "Tool from Org A", Map.of("type", "object", "properties", Map.of())),
                new McpToolDescriptor("org_b_tool", "Tool from Org B", Map.of("type", "object", "properties", Map.of()))));

        service.refreshTools();

        verify(mcpSettingsService).isAnyServerEnabled();
        verify(mcpSettingsService, never()).getEffectiveSettings();
        verify(toolCatalogService).listGlobalTools();
    }

    @Test
    void refreshTools_skipsServerStartWhenNoOrgHasMcpEnabled() {
        when(mcpSettingsService.isAnyServerEnabled()).thenReturn(false);

        service.refreshTools();

        verify(mcpSettingsService).isAnyServerEnabled();
        verify(toolCatalogService, never()).listGlobalTools();
    }
}
