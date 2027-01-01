package com.app.api.controller;

import com.app.api.config.PublicFormExceptionHandler;
import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.api.service.WorkflowExecutionService;
import com.app.api.exception.RootAdmissionUnavailableException;
import com.app.persistence.entity.FormRegistrationEntity;
import com.app.api.service.auth.AuthSessionService;
import com.app.api.service.auth.UserAuthService;
import com.app.api.service.form.FormPublicOrchestrationService;
import com.app.api.service.form.FormSessionTokenService;
import com.app.api.service.form.FormStepResponseService;
import com.app.api.service.form.FormSubmissionStoreService;
import com.app.api.service.form.TestFormAccessGuard;
import com.app.common.auth.OrganizationRole;
import com.app.common.entity.AuthSession;
import com.app.common.entity.OrganizationMembership;
import com.app.common.entity.UserAccount;
import com.app.common.model.form.FormSlugUtils;
import com.app.common.model.trigger.FormEnvironment;
import com.app.persistence.repository.FormRegistrationRepository;
import com.app.persistence.repository.OrganizationMembershipRepository;
import com.app.persistence.repository.OrganizationRepository;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowExecutionRepository;
import com.app.persistence.repository.WorkflowTaskExecutionRepository;
import com.app.persistence.repository.WorkflowVersionRepository;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class PublicFormTestAccessMvcTest {
    private final AuthSessionService sessions = mock(AuthSessionService.class);
    private final UserAuthService users = mock(UserAuthService.class);
    private final OrganizationMembershipRepository memberships = mock(OrganizationMembershipRepository.class);
    private final OrganizationRepository organizations = mock(OrganizationRepository.class);
    private final FormRegistrationRepository registrations = mock(FormRegistrationRepository.class);
    private final WorkflowDefinitionRepository definitions = mock(WorkflowDefinitionRepository.class);
    private final WorkflowExecutionService executions = mock(WorkflowExecutionService.class);
    private final WorkflowExecutionRepository executionRepository = mock(WorkflowExecutionRepository.class);
    private final FormSessionTokenService formSessions = mock(FormSessionTokenService.class);
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        TestFormAccessGuard guard = new TestFormAccessGuard(sessions, users, memberships, organizations,
                new WorkflowSecurityProperties());
        FormPublicOrchestrationService service = new FormPublicOrchestrationService(registrations, definitions,
                mock(WorkflowVersionRepository.class), new WorkflowVersionSnapshotMapper(),
                executionRepository, mock(WorkflowTaskExecutionRepository.class), executions, formSessions,
                mock(FormStepResponseService.class), mock(FormSubmissionStoreService.class), guard);
        mvc = MockMvcBuilders.standaloneSetup(new PublicFormController(service))
                .setControllerAdvice(new PublicFormExceptionHandler()).build();
    }

    @Test
    void testRoutesRequireSignInBeforeResolvingSlugOrStepToken() throws Exception {
        when(sessions.readSessionTokenFromCookie(any(HttpServletRequest.class))).thenReturn(Optional.empty());
        mvc.perform(get("/forms/public/test/intake"))
                .andExpect(status().isUnauthorized()).andExpect(header().string("Cache-Control", "no-store"));
        for (String body : new String[]{"{\"answers\":{}}", "{\"sessionToken\":\"synthetic\",\"answers\":{}}"}) {
            mvc.perform(post("/forms/public/test/intake/submit").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isUnauthorized()).andExpect(header().string("Cache-Control", "no-store"));
        }
        verifyNoInteractions(registrations, definitions, executions, executionRepository, formSessions);
    }

    @Test
    void cookiePostRejectsForeignOrMissingOriginBeforeSessionAndFormLookupButTrustedPostReachesRegistration() throws Exception {
        authenticated();
        mvc.perform(cookiePost().header("Origin", "https://attacker.example"))
                .andExpect(status().isForbidden()).andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(cookiePost())
                .andExpect(status().isForbidden()).andExpect(header().string("Cache-Control", "no-store"));
        verify(sessions, never()).requireValidSession(anyString());
        verifyNoInteractions(registrations, definitions, executions, executionRepository, formSessions);

        String slug = FormSlugUtils.registrationSlug("intake", FormEnvironment.TEST);
        when(registrations.findByEnvironmentAndSlugAndActiveTrue(FormEnvironment.TEST, slug)).thenReturn(Optional.empty());
        mvc.perform(cookiePost().header("Origin", "https://app.example"))
                .andExpect(status().isNotFound()).andExpect(header().string("Cache-Control", "no-store"));
        verify(registrations).findByEnvironmentAndSlugAndActiveTrue(FormEnvironment.TEST, slug);
        verifyNoInteractions(definitions, executions, executionRepository, formSessions);
    }

    @Test
    void authenticatedTestFormStillDeniesBeforeDefinitionOrDispatchWhenDurableAdmissionRequired() throws Exception {
        authenticated();
        String slug = FormSlugUtils.registrationSlug("intake", FormEnvironment.TEST);
        FormRegistrationEntity registration = new FormRegistrationEntity();
        registration.setSlug(slug);
        registration.setEnvironment(FormEnvironment.TEST);
        registration.setActive(true);
        registration.setOrganizationId("org-1");
        registration.setWorkflowDefinitionId("wf-1");
        when(registrations.findByEnvironmentAndSlugAndActiveTrue(FormEnvironment.TEST, slug))
                .thenReturn(Optional.of(registration));
        doThrow(new RootAdmissionUnavailableException()).when(executions).requireLegacyRootIngressAvailable();
        mvc.perform(cookiePost().header("Origin", "https://app.example"))
                .andExpect(status().isServiceUnavailable()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.errorCode").value("ROOT_ADMISSION_UNAVAILABLE"));
        verify(executions).requireLegacyRootIngressAvailable();
        verifyNoMoreInteractions(executions);
        verifyNoInteractions(definitions, executionRepository, formSessions);
    }

    @Test
    void productionGetDoesNotUseCookieAuthority() throws Exception {
        String slug = FormSlugUtils.registrationSlug("intake", FormEnvironment.PROD);
        when(registrations.findByEnvironmentAndSlugAndActiveTrue(FormEnvironment.PROD, slug)).thenReturn(Optional.empty());
        mvc.perform(get("/forms/public/intake")).andExpect(status().isNotFound());
        verify(registrations).findByEnvironmentAndSlugAndActiveTrue(FormEnvironment.PROD, slug);
        verifyNoInteractions(sessions, users, memberships, organizations);
    }

    private MockHttpServletRequestBuilder cookiePost() {
        return post("/forms/public/test/intake/submit").cookie(new Cookie("workflow", "synthetic"))
                .header("Host", "app.example").header("X-Forwarded-Proto", "https")
                .contentType(MediaType.APPLICATION_JSON).content("{\"answers\":{}}");
    }

    private void authenticated() {
        ObjectId userId = new ObjectId();
        AuthSession session = new AuthSession();
        session.setUserId(userId);
        session.setActiveOrganizationId("org-1");
        UserAccount account = mock(UserAccount.class);
        when(account.getId()).thenReturn(userId);
        OrganizationMembership membership = new OrganizationMembership();
        membership.setUserId(userId);
        membership.setOrganizationId("org-1");
        membership.setRole(OrganizationRole.MEMBER);
        when(sessions.readSessionTokenFromCookie(any(HttpServletRequest.class))).thenReturn(Optional.of("synthetic"));
        when(sessions.requireValidSession("synthetic")).thenReturn(session);
        when(users.requireUser(session)).thenReturn(account);
        when(organizations.existsById("org-1")).thenReturn(true);
        when(memberships.findByUserIdAndOrganizationId(userId, "org-1")).thenReturn(Optional.of(membership));
    }
}
