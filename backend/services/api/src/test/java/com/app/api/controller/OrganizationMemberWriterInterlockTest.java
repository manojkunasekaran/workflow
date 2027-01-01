package com.app.api.controller;

import com.app.api.config.GlobalExceptionHandler;
import com.app.api.config.AuthProperties;
import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.api.context.AuthContext;
import com.app.api.context.OrganizationContext;
import com.app.api.dto.InviteMemberRequest;
import com.app.api.exception.SourceWriterUnavailableException;
import com.app.api.service.organization.OrganizationAdminAccess;
import com.app.api.service.organization.OrganizationMemberService;
import com.app.api.service.organization.GuardedMembershipMutationService;
import com.app.persistence.admission.GuardedOrganizationMembershipWriter;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import com.app.common.auth.OrganizationRole;
import com.app.common.entity.OrganizationMembership;
import com.app.common.entity.UserAccount;
import com.app.persistence.repository.OrganizationMembershipRepository;
import com.app.persistence.repository.UserAccountRepository;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class OrganizationMemberWriterInterlockTest {
    private final OrganizationMembershipRepository members=mock(OrganizationMembershipRepository.class);
    private final UserAccountRepository users=mock(UserAccountRepository.class);
    private final WorkflowApiProperties properties=new WorkflowApiProperties();
    private final OrganizationMemberService service=new OrganizationMemberService(members,users,properties);

    @AfterEach
    void clearContext() {
        AuthContext.clear();
        OrganizationContext.clear();
    }

    @Test
    void requiredModeDeniesAllMemberMutationPathsWithoutRepositoryOrLegacyFallback() throws Exception {
        properties.setSourceWriterMode(WorkflowApiProperties.SourceWriterMode.DURABLE_REQUIRED);
        assertThrows(SourceWriterUnavailableException.class,()->service.addMember(null));
        assertThrows(SourceWriterUnavailableException.class,()->service.updateMemberRole("arbitrary",null));
        assertThrows(SourceWriterUnavailableException.class,()->service.removeMember("arbitrary"));
        var security = new WorkflowSecurityProperties();
        String origin = "https://app.example.test";
        security.setAllowedOrigins(List.of(origin));
        var provider = new StaticListableBeanFactory().getBeanProvider(GuardedOrganizationMembershipWriter.class);
        var guarded = new GuardedMembershipMutationService(properties, security, provider);
        var mvc=MockMvcBuilders.standaloneSetup(new OrganizationMemberController(service,mock(OrganizationAdminAccess.class),properties,guarded))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        String path="/organizations/members";
        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{\"userId\":\"synthetic\"}"))
                .andExpect(status().isServiceUnavailable()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.errorCode").value("SOURCE_WRITER_UNAVAILABLE"))
                .andExpect(jsonPath("$.message").value("Organization member changes are unavailable."));
        for(var request:List.of(
                put(path+"/synthetic/role").header("Origin",origin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRole\":\"ORGANIZATION_ADMIN\",\"role\":\"MEMBER\"}"),
                delete(path+"/synthetic").header("Origin",origin).param("expectedRole","MEMBER"))) {
            mvc.perform(request).andExpect(status().isServiceUnavailable())
                    .andExpect(header().string("Cache-Control","no-store"))
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                    .andExpect(jsonPath("$.message").value("Organization member changes are unavailable."));
        }
        verifyNoInteractions(members,users);
        OrganizationContext.setOrganizationId("org-a");
        when(members.findByOrganizationId("org-a")).thenReturn(List.of());
        mvc.perform(get(path).accept(MediaType.APPLICATION_JSON)).andExpect(status().isOk()).andExpect(content().json("[]"));
        verify(members).findByOrganizationId("org-a");
        verifyNoMoreInteractions(members);
        verifyNoInteractions(users);
    }

    @Test
    void legacyDefaultPreservesExistingAddRoleAndRemoveCalls() {
        OrganizationContext.setOrganizationId("org-a");
        ObjectId actor=new ObjectId(),target=new ObjectId(),membershipId=new ObjectId();
        AuthContext.set(actor,"synthetic-session",false);
        assertThat(properties.getSourceWriterMode()).isEqualTo(WorkflowApiProperties.SourceWriterMode.LEGACY);
        var account=new UserAccount(); account.setId(target);
        when(users.findById(target)).thenReturn(Optional.of(account));
        when(members.findByUserIdAndOrganizationId(target,"org-a")).thenReturn(Optional.empty());
        when(members.save(any(OrganizationMembership.class))).thenAnswer(invocation->invocation.getArgument(0));
        var invite=new InviteMemberRequest(); invite.setUserId(target.toHexString());
        assertThat(service.addMember(invite).getRole()).isEqualTo(OrganizationRole.MEMBER);
        var membership=new OrganizationMembership();
        membership.setId(membershipId); membership.setUserId(target); membership.setOrganizationId("org-a");
        membership.setRole(OrganizationRole.MEMBER);
        when(members.findById(membershipId)).thenReturn(Optional.of(membership));
        assertThat(service.updateMemberRole(membershipId.toHexString(),OrganizationRole.ORGANIZATION_ADMIN).getRole())
                .isEqualTo(OrganizationRole.ORGANIZATION_ADMIN);
        service.removeMember(membershipId.toHexString());
        verify(members,times(2)).save(any(OrganizationMembership.class));
        verify(members).deleteById(membershipId);
        properties.setSourceWriterMode(null);
        assertThrows(SourceWriterUnavailableException.class,()->service.removeMember(membershipId.toHexString()));
        verify(members,times(1)).deleteById(membershipId);
    }

    @Test
    void explicitBindingHasNoEnabledModeAndDoesNotChangeRootMode() {
        var runner=new ApplicationContextRunner().withUserConfiguration(Binding.class);
        runner.withPropertyValues("workflow.auth.mode=demo", "workflow.api.source-writer-mode=DURABLE_REQUIRED").run(context->{
            assertThat(context).hasNotFailed();
            var configured=context.getBean(WorkflowApiProperties.class);
            assertThat(configured.legacySourceWritesAvailable()).isFalse();
            assertThat(configured.getExecution().legacyRootIngressAvailable()).isTrue();
        });
        runner.withPropertyValues("workflow.api.source-writer-mode=DURABLE_ENABLED")
                .run(context->assertThat(context).hasFailed());
    }

    @Configuration(proxyBeanMethods=false)
    @EnableConfigurationProperties({WorkflowApiProperties.class, AuthProperties.class})
    static class Binding {}
}
