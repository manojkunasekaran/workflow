package com.app.api.controller;

import com.app.api.config.GlobalExceptionHandler;
import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.service.GuardedManualUnpublishService;
import com.app.api.dto.PublishWorkflowResponse;
import com.app.api.dto.RestoreWorkflowVersionResponse;
import com.app.api.dto.WorkflowAuditLogResponse;
import com.app.api.dto.WorkflowDefinitionResponse;
import com.app.api.dto.WorkflowDtoMapper;
import com.app.api.dto.WorkflowVersionResponse;
import com.app.api.dto.WorkflowVersionSummaryResponse;
import com.app.api.service.WorkflowAuditService;
import com.app.api.service.WorkflowDefinitionService;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.enums.WorkflowAuditAction;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.exception.ValidationException;
import com.app.common.model.trigger.PollConfig;
import com.app.common.model.trigger.PollHttpConfig;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.common.model.trigger.WebhookConfig;
import com.app.common.model.trigger.WebhookInboundConfig;
import com.app.common.model.trigger.WebhookVerificationMode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(WorkflowDefinitionController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import(GlobalExceptionHandler.class)
class WorkflowDefinitionControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private WorkflowDefinitionService service;

    @MockBean
    private WorkflowAuditService auditService;

    @MockBean
    private GuardedManualUnpublishService guardedUnpublish;

    @MockBean
    private WorkflowApiProperties workflow;

    @Test
    void getWorkflow_masksWebhookSecretAndPollHeadersAndIncludesLifecycleFields() throws Exception {
        WorkflowDefinition def = WorkflowDefinition.builder()
                .id("wf-1")
                .organizationId("org-1")
                .name("Masked WF")
                .draftVersion(2)
                .publishedVersion(1)
                .status(WorkflowStatus.PUBLISHED)
                .hasUnpublishedChanges(true)
                .trigger(TriggerConfig.builder()
                        .type(TriggerType.WEBHOOK)
                        .webhook(WebhookConfig.builder()
                                .inbound(WebhookInboundConfig.builder()
                                        .verificationMode(WebhookVerificationMode.HMAC_SHA256)
                                        .secret("raw-webhook-secret")
                                        .build())
                                .build())
                        .poll(PollConfig.builder()
                                .http(PollHttpConfig.builder()
                                        .url("https://api.example.com/events")
                                        .headers(Map.of("Authorization", "Bearer raw-poll-token", "Accept", "application/json"))
                                        .build())
                                .build())
                        .build())
                .build();
        def.setCreatedBy("user-1");
        def.setLastModifiedBy("user-2");

        when(service.getWorkflowDefinitionById("wf-1")).thenReturn(Optional.of(def));

        mockMvc.perform(get("/workflows/wf-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.organizationId").value("org-1"))
                .andExpect(jsonPath("$.createdBy").value("user-1"))
                .andExpect(jsonPath("$.lastModifiedBy").value("user-2"))
                .andExpect(jsonPath("$.status").value("PUBLISHED"))
                .andExpect(jsonPath("$.publishedVersion").value(1))
                .andExpect(jsonPath("$.trigger.webhook.inbound.secret").value(WorkflowDtoMapper.MASKED_SECRET))
                .andExpect(jsonPath("$.trigger.webhook.inbound.hasInboundSecret").value(true))
                .andExpect(jsonPath("$.trigger.poll.http.headers.Authorization").value(WorkflowDtoMapper.MASKED_SECRET))
                .andExpect(jsonPath("$.trigger.poll.http.headers.Accept").value("application/json"))
                .andExpect(content().string(not(containsString("raw-webhook-secret"))))
                .andExpect(content().string(not(containsString("raw-poll-token"))));
    }

    @Test
    void publishUnpublishVersionsRestoreAudits_returnExpectedDtos() throws Exception {
        WorkflowDefinitionResponse wfResp = WorkflowDefinitionResponse.builder()
                .id("wf-1")
                .organizationId("org-1")
                .status(WorkflowStatus.PUBLISHED)
                .publishedVersion(1)
                .draftVersion(1)
                .hasUnpublishedChanges(false)
                .build();
        WorkflowVersionResponse verResp = WorkflowVersionResponse.builder()
                .id("ver-1")
                .workflowDefinitionId("wf-1")
                .version(1)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .changeNote("v1 launch")
                .build();

        when(service.publishWorkflow(eq("wf-1"), any())).thenReturn(
                PublishWorkflowResponse.builder().workflow(wfResp).version(verResp).build());

        mockMvc.perform(post("/workflows/wf-1/publish")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"changeNote\":\"v1 launch\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workflow.status").value("PUBLISHED"))
                .andExpect(jsonPath("$.version.version").value(1));

        when(workflow.legacySourceWritesAvailable()).thenReturn(true);
        when(service.unpublishWorkflow(eq("wf-1"), any())).thenReturn(
                WorkflowDefinitionResponse.builder().id("wf-1").status(WorkflowStatus.DRAFT).hasUnpublishedChanges(true).build());

        mockMvc.perform(post("/workflows/wf-1/unpublish")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"maintenance\"}"))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value("DRAFT"));

        when(service.listVersions(eq("wf-1"), anyBoolean(), any()))
                .thenReturn(new PageImpl<>(List.of(WorkflowVersionSummaryResponse.builder()
                        .id("ver-1").workflowDefinitionId("wf-1").version(1).build()), PageRequest.of(0, 20), 1));

        mockMvc.perform(get("/workflows/wf-1/versions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].version").value(1));

        when(service.getVersion("wf-1", 1)).thenReturn(verResp);
        mockMvc.perform(get("/workflows/wf-1/versions/1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1));

        when(service.restoreVersion(eq("wf-1"), eq(1), any())).thenReturn(
                RestoreWorkflowVersionResponse.builder()
                        .workflow(wfResp)
                        .restoredFromVersion(1)
                        .published(false)
                        .build());

        mockMvc.perform(post("/workflows/wf-1/versions/1/restore")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"publish\":false,\"changeNote\":\"stage\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.restoredFromVersion").value(1))
                .andExpect(jsonPath("$.published").value(false));

        when(auditService.getWorkflowAudits(eq("wf-1"), any(), any()))
                .thenReturn(new PageImpl<>(List.of(WorkflowAuditLogResponse.builder()
                        .id("aud-1")
                        .workflowDefinitionId("wf-1")
                        .action(WorkflowAuditAction.PUBLISHED)
                        .timestamp(Instant.now())
                        .build())));

        mockMvc.perform(get("/workflows/wf-1/audits"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].action").value("PUBLISHED"));
    }

    @Test
    void crossOrgAndBadInputs_returnClean404And400WithoutStackTraces() throws Exception {
        when(service.getWorkflowDefinitionById("foreign")).thenReturn(Optional.empty());
        mockMvc.perform(get("/workflows/foreign"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("RESOURCE_NOT_FOUND"));

        doThrow(new ResourceNotFoundException("WorkflowDefinition", "foreign"))
                .when(service).deleteWorkflowDefinition("foreign");
        mockMvc.perform(delete("/workflows/foreign"))
                .andExpect(status().isNotFound());

        when(service.publishWorkflow(eq("wf-1"), any()))
                .thenThrow(new ValidationException("changeNote must not exceed 500 characters"));
        mockMvc.perform(post("/workflows/wf-1/publish")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"changeNote\":\"too long\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_ERROR"))
                .andExpect(content().string(not(containsString("com.app."))));

        mockMvc.perform(get("/workflows/wf-1/versions/not-a-number"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("BAD_REQUEST"))
                .andExpect(content().string(not(containsString("stacktrace"))));

        mockMvc.perform(post("/workflows")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{bad-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("BAD_REQUEST"));

        when(service.createWorkflowDefinition(any(), any())).thenReturn(
                WorkflowDefinition.builder().id("wf-new").organizationId("org-1").status(WorkflowStatus.DRAFT).build());
        mockMvc.perform(post("/workflows")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Test\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("wf-new"));

        when(service.updateWorkflowDefinition(eq("wf-1"), any(), any())).thenReturn(
                WorkflowDefinition.builder().id("wf-1").organizationId("org-1").status(WorkflowStatus.DRAFT).build());
        mockMvc.perform(put("/workflows/wf-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Updated\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("wf-1"));

        when(service.listVersions(eq("wf-1"), anyBoolean(), any()))
                .thenThrow(new ValidationException("Unsupported sort property"));
        mockMvc.perform(get("/workflows/wf-1/versions").param("sort", "$where,asc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.message").value("Unsupported sort property"));
    }
}
