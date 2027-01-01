package com.app.api.service.mcp;

import com.app.api.dto.McpAuditLogResponse;
import com.app.api.service.organization.OrganizationAccess;
import com.app.common.entity.TriggerMcpLog;
import com.app.common.exception.ValidationException;
import com.app.persistence.repository.TriggerMcpLogRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class McpAuditServiceTest {

    @Mock
    private TriggerMcpLogRepository logRepository;

    @Mock
    private OrganizationAccess organizationAccess;

    private McpAuditService service;

    @BeforeEach
    void setUp() {
        service = new McpAuditService(logRepository, organizationAccess);
    }

    @Test
    void getLogs_scopesByOrganizationIdCapsPageSizeAndMapsToDto() {
        when(organizationAccess.requireOrganizationId()).thenReturn("org-1");
        TriggerMcpLog entry = TriggerMcpLog.builder()
                .id("log-1")
                .organizationId("org-1")
                .registrationId("reg-1")
                .workflowDefinitionId("wf-1")
                .endpoint("/mcp")
                .toolName("lookup_order")
                .authSuccess(true)
                .success(true)
                .executionId("exec-1")
                .timestamp(Instant.parse("2026-12-25T10:00:00Z"))
                .durationMs(15L)
                .build();
        when(logRepository.findByOrganizationIdOrderByTimestampDesc(eq("org-1"), any()))
                .thenReturn(new PageImpl<>(List.of(entry)));

        Page<McpAuditLogResponse> result = service.getLogs(PageRequest.of(0, 500));

        assertThat(result.getTotalElements()).isEqualTo(1);
        McpAuditLogResponse dto = result.getContent().get(0);
        assertThat(dto.getId()).isEqualTo("log-1");
        assertThat(dto.getToolName()).isEqualTo("lookup_order");
        assertThat(dto.getExecutionId()).isEqualTo("exec-1");

        ArgumentCaptor<Pageable> pageableCaptor = ArgumentCaptor.forClass(Pageable.class);
        verify(logRepository).findByOrganizationIdOrderByTimestampDesc(eq("org-1"), pageableCaptor.capture());
        assertThat(pageableCaptor.getValue().getPageSize()).isEqualTo(100);
        verify(logRepository, never()).findAllByOrderByTimestampDesc(any());

        service.getLogs(PageRequest.of(0, 20, Sort.by(Sort.Direction.DESC, "timestamp")));
        assertThrows(ValidationException.class, () ->
                service.getLogs(PageRequest.of(0, 20, Sort.by(Sort.Direction.ASC, "$where"))));
    }

    @Test
    void logRequest_persistsOrganizationId() {
        when(logRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.logRequest("org-2", "/mcp", "reg-2", "wf-2", "tool_x", true, null, "exec-2", System.currentTimeMillis());

        ArgumentCaptor<TriggerMcpLog> captor = ArgumentCaptor.forClass(TriggerMcpLog.class);
        verify(logRepository).save(captor.capture());
        assertThat(captor.getValue().getOrganizationId()).isEqualTo("org-2");
        assertThat(captor.getValue().getWorkflowDefinitionId()).isEqualTo("wf-2");
    }
}
