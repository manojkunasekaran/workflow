package com.app.api.controller;

import com.app.api.config.GlobalExceptionHandler;
import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.api.context.AuthContext;
import com.app.api.context.OrganizationContext;
import com.app.api.dto.OrgMemberResponse;
import com.app.api.service.organization.GuardedMembershipMutationService;
import com.app.api.service.organization.OrganizationAdminAccess;
import com.app.api.service.organization.OrganizationMemberService;
import com.app.common.auth.OrganizationRole;
import com.app.persistence.admission.GuardedOrganizationMembershipWriter;
import com.app.persistence.admission.GuardedOrganizationMembershipWriter.Result;
import com.app.persistence.admission.GuardedOrganizationMembershipWriter.Status;
import com.app.persistence.repository.OrganizationMembershipRepository;
import com.app.persistence.repository.UserAccountRepository;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class GuardedMembershipMutationMvcTest {
    private final ObjectId actor = new ObjectId();
    private final String org = "tenant-a";
    private final String hash = "a".repeat(64);
    private final String target = "0123456789abcdef01234567";
    private final String origin = "https://app.example.test";
    private final WorkflowApiProperties workflow = new WorkflowApiProperties();
    private final WorkflowSecurityProperties security = new WorkflowSecurityProperties();
    private final OrganizationAdminAccess admin = mock(OrganizationAdminAccess.class);
    private final OrganizationMemberService legacy = mock(OrganizationMemberService.class);
    private final GuardedOrganizationMembershipWriter durable = mock(GuardedOrganizationMembershipWriter.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<GuardedOrganizationMembershipWriter> provider = mock(ObjectProvider.class);
    private MockMvc mvc;

    @BeforeEach void setup() {
        AuthContext.set(actor, hash, false);
        OrganizationContext.setOrganizationId(org);
        security.setAllowedOrigins(List.of(origin));
        var guarded = new GuardedMembershipMutationService(workflow, security, provider);
        mvc = MockMvcBuilders.standaloneSetup(new OrganizationMemberController(legacy, admin, workflow, guarded))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @AfterEach void clear() { AuthContext.clear(); OrganizationContext.clear(); }

    private String rolePath() { return "/organizations/members/" + target + "/role"; }
    private void required() { workflow.setSourceWriterMode(WorkflowApiProperties.SourceWriterMode.DURABLE_REQUIRED); }

    @Test void legacyUsesOnlyExistingServiceWithNoDurableFallback() throws Exception {
        when(legacy.updateMemberRole(target, OrganizationRole.MEMBER))
                .thenReturn(OrgMemberResponse.builder().membershipId(target).role(OrganizationRole.MEMBER).build());
        mvc.perform(put(rolePath()).contentType(MediaType.APPLICATION_JSON).content("{\"role\":\"MEMBER\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.membershipId").value(target));
        mvc.perform(delete("/organizations/members/" + target)).andExpect(status().isNoContent());
        verify(legacy).updateMemberRole(target, OrganizationRole.MEMBER);
        verify(legacy).removeMember(target);
        verifyNoInteractions(provider, durable);
    }

    @Test void requiredModeWithoutBeanNeverFallsBackAndUnknownModeAlsoDenies() throws Exception {
        required();
        mvc.perform(put(rolePath()).header("Origin", origin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRole\":\"ORGANIZATION_ADMIN\",\"role\":\"MEMBER\"}"))
                .andExpect(status().isServiceUnavailable()).andExpect(header().string("Cache-Control", "no-store"));
        workflow.setSourceWriterMode(null);
        mvc.perform(delete("/organizations/members/" + target).header("Origin", origin)
                        .param("expectedRole", "MEMBER"))
                .andExpect(status().isServiceUnavailable());
        verifyNoInteractions(legacy, durable);
    }

    @Test void actualGuardDeniesMissingOriginAndExpectedRoleBeforeWriter() throws Exception {
        required();
        when(provider.getIfAvailable()).thenReturn(durable);
        mvc.perform(put(rolePath()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRole\":\"MEMBER\",\"role\":\"ORGANIZATION_ADMIN\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(put(rolePath()).header("Origin", origin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"MEMBER\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(delete("/organizations/members/" + target).header("Origin", origin))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(legacy, durable);
    }

    @Test void guardedRoleAndRevokeBindExactVerifiedContextAndReturnOnlyImmutableReceipt() throws Exception {
        required();
        when(provider.getIfAvailable()).thenReturn(durable);
        String eventId = UUID.randomUUID().toString();
        when(durable.changeRole(actor, org, hash, target, OrganizationRole.MEMBER, OrganizationRole.ORGANIZATION_ADMIN))
                .thenReturn(new Result(Status.ACCEPTED, eventId));
        when(durable.revoke(actor, org, hash, target, OrganizationRole.ORGANIZATION_ADMIN))
                .thenReturn(new Result(Status.ACCEPTED, eventId));
        mvc.perform(put(rolePath()).header("Origin", origin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRole\":\"MEMBER\",\"role\":\"ORGANIZATION_ADMIN\",\"actor\":\"forged\",\"organization\":\"tenant-b\"}"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().json("{\"operation\":\"ROLE_CHANGE\",\"acknowledgement\":\"ACCEPTED\",\"eventId\":\"" + eventId + "\"}", true));
        mvc.perform(delete("/organizations/members/" + target).header("Origin", origin)
                        .param("expectedRole", "ORGANIZATION_ADMIN"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.operation").value("REVOKE"));
        verify(durable).changeRole(actor, org, hash, target, OrganizationRole.MEMBER, OrganizationRole.ORGANIZATION_ADMIN);
        verify(durable).revoke(actor, org, hash, target, OrganizationRole.ORGANIZATION_ADMIN);
        verifyNoInteractions(legacy);
    }

    @Test void roleConflictAndCommitUncertaintyAreNotPresentedAsSuccess() throws Exception {
        required();
        when(provider.getIfAvailable()).thenReturn(durable);
        when(durable.changeRole(actor, org, hash, target, OrganizationRole.MEMBER, OrganizationRole.ORGANIZATION_ADMIN))
                .thenReturn(new Result(Status.CONFLICT, null), new Result(Status.RECONCILIATION_REQUIRED, null));
        for (int expected : new int[] {409, 503}) {
            mvc.perform(put(rolePath()).header("Origin", origin).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"expectedRole\":\"MEMBER\",\"role\":\"ORGANIZATION_ADMIN\"}"))
                    .andExpect(status().is(expected)).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.eventId").doesNotExist());
        }
        verifyNoInteractions(legacy);
    }

    @Test void addMemberRemainsBlockedInRequiredModeEvenWhenGuardedWriterIsPresent() throws Exception {
        required();
        var memberships = mock(OrganizationMembershipRepository.class);
        var users = mock(UserAccountRepository.class);
        var existingService = new OrganizationMemberService(memberships, users, workflow);
        var guarded = new GuardedMembershipMutationService(workflow, security, provider);
        when(provider.getIfAvailable()).thenReturn(durable);
        var actual = MockMvcBuilders.standaloneSetup(new OrganizationMemberController(existingService, admin, workflow, guarded))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        actual.perform(post("/organizations/members").header("Origin", origin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"userId\":\"" + target + "\",\"role\":\"MEMBER\"}"))
                .andExpect(status().isServiceUnavailable());
        verifyNoInteractions(memberships, users, durable);
    }
}
