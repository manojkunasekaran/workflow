package com.app.api.controller;

import com.app.api.config.GlobalExceptionHandler;
import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.api.context.AuthContext;
import com.app.api.context.OrganizationContext;
import com.app.api.dto.WorkflowDefinitionResponse;
import com.app.api.service.GuardedManualUnpublishService;
import com.app.api.service.WorkflowAuditService;
import com.app.api.service.WorkflowDefinitionService;
import com.app.common.enums.WorkflowStatus;
import com.app.persistence.admission.GuardedManualUnpublishWriter;
import com.app.persistence.admission.GuardedManualUnpublishWriter.Result;
import com.app.persistence.admission.GuardedManualUnpublishWriter.Status;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class GuardedManualUnpublishMvcTest {
    private final WorkflowApiProperties properties = new WorkflowApiProperties();
    private final WorkflowSecurityProperties security = new WorkflowSecurityProperties();
    private final WorkflowDefinitionService legacy = mock(WorkflowDefinitionService.class);
    private final WorkflowAuditService audit = mock(WorkflowAuditService.class);
    private final GuardedManualUnpublishWriter writer = mock(GuardedManualUnpublishWriter.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<GuardedManualUnpublishWriter> provider = mock(ObjectProvider.class);
    private final ObjectId actor = new ObjectId();
    private final String session = "a".repeat(64), org = "tenant-a", origin = "https://app.example.test";
    private final String path = "/workflows/wf-1/unpublish";
    private final Instant old = Instant.parse("2027-01-01T00:00:00Z");
    private final String body = "{\"expectedDraftVersion\":8,\"expectedPublishedVersion\":3,\"expectedUpdatedAt\":\"2027-01-01T00:00:00Z\"}";
    private MockMvc mvc;

    @BeforeEach void setup() {
        security.setAllowedOrigins(List.of(origin));
        AuthContext.set(actor, session, false);
        OrganizationContext.setOrganizationId(org);
        var service = new GuardedManualUnpublishService(properties, security, provider);
        mvc = MockMvcBuilders.standaloneSetup(new WorkflowDefinitionController(legacy, audit, properties, service))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @AfterEach void clear() { AuthContext.clear(); OrganizationContext.clear(); }

    private void required() {
        properties.setSourceWriterMode(WorkflowApiProperties.SourceWriterMode.DURABLE_REQUIRED);
        properties.getExecution().setRootAdmissionMode(WorkflowApiProperties.RootAdmissionMode.DURABLE_REQUIRED);
        properties.getExecution().setManualAdmissionMode(WorkflowApiProperties.ManualAdmissionMode.DURABLE_REQUIRED);
    }

    @Test void legacyUsesExistingViewOnly() throws Exception {
        when(legacy.unpublishWorkflow(eq("wf-1"), any())).thenReturn(WorkflowDefinitionResponse.builder()
                .id("wf-1").status(WorkflowStatus.DRAFT).build());
        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{\"note\":\"legacy-note\"}"))
                .andExpect(status().isOk()).andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").value("wf-1"));
        verify(legacy).unpublishWorkflow(eq("wf-1"), any());
        verifyNoInteractions(provider, writer);
    }

    @Test void requiredModeWithLegacyRootOrMissingWriterNeverFallsBack() throws Exception {
        properties.setSourceWriterMode(WorkflowApiProperties.SourceWriterMode.DURABLE_REQUIRED);
        mvc.perform(post(path).header("Origin", origin).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isServiceUnavailable()).andExpect(header().string("Cache-Control", "no-store"));
        required();
        mvc.perform(post(path).header("Origin", origin).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isServiceUnavailable()).andExpect(header().string("Cache-Control", "no-store"));
        verifyNoInteractions(legacy, writer);
    }

    @Test void resolvedOriginAndExactRevisionRequiredAndFreeTextRejected() throws Exception {
        required();
        when(provider.getIfAvailable()).thenReturn(writer);
        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isForbidden());
        mvc.perform(post(path).header("Origin", origin).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post(path).header("Origin", origin).contentType(MediaType.APPLICATION_JSON)
                        .content(body.substring(0, body.length() - 1) + ",\"note\":\"do-not-persist\"}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(legacy, writer);
    }

    @Test void committedReceiptContainsOnlyImmutableTransitionMetadataAndVerifiedContextIsBound() throws Exception {
        required();
        when(provider.getIfAvailable()).thenReturn(writer);
        String event = UUID.randomUUID().toString();
        when(writer.unpublish(actor, org, session, "wf-1", 8, 3, old))
                .thenReturn(new Result(Status.ACCEPTED, event, 8, 3, old.plusSeconds(1)));
        mvc.perform(post(path).header("Origin", origin).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.status").value("ACCEPTED")).andExpect(jsonPath("$.eventId").value(event))
                .andExpect(jsonPath("$.draftVersion").value(8)).andExpect(jsonPath("$.previousPublishedVersion").value(3))
                .andExpect(jsonPath("$.tasks").doesNotExist()).andExpect(jsonPath("$.name").doesNotExist());
        verify(writer).unpublish(actor, org, session, "wf-1", 8, 3, old);
        verifyNoInteractions(legacy);
    }

    @Test void conflictUnsupportedAndUncertaintyAreNotSuccessAndNeverReachLegacy() throws Exception {
        required();
        when(provider.getIfAvailable()).thenReturn(writer);
        when(writer.unpublish(actor, org, session, "wf-1", 8, 3, old)).thenReturn(
                new Result(Status.CONFLICT, null, null, null, null),
                new Result(Status.UNSUPPORTED, null, null, null, null),
                new Result(Status.RECONCILIATION_REQUIRED, null, null, null, null));
        for (int code : new int[]{409, 409, 503}) {
            mvc.perform(post(path).header("Origin", origin).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().is(code)).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.eventId").doesNotExist());
        }
        verifyNoInteractions(legacy);
    }
}
