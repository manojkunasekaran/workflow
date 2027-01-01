package com.app.api.audit;

import com.app.api.config.AuthProperties;
import com.app.api.context.AuthContext;
import com.app.api.context.OrganizationContext;
import com.app.api.context.SessionOrganizationContextFilter;
import com.app.api.controller.AiProposalValidationController;
import com.app.api.service.AiProposalValidationService;
import com.app.api.service.auth.AuthSessionService;
import com.app.api.service.auth.OrganizationMembershipService;
import com.app.api.service.auth.UserAuthService;
import com.app.common.auth.AuthMode;
import com.app.common.auth.AuthenticationProtocol;
import com.app.common.auth.SignInMethod;
import com.app.common.entity.AuthSession;
import com.app.common.entity.UserAccount;
import com.app.common.model.ai.AiDraftProposalParser;
import com.app.common.model.ai.AiProposalPreviewProjection;
import com.app.persistence.admission.AiProposalValidationStore;
import com.app.persistence.admission.CanonicalRequestAuditStore.Result;
import com.app.persistence.admission.CanonicalRequestAuditStore.Route;
import com.app.persistence.repository.OrganizationRepository;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AiProposalValidationControllerMvcTest {
    private static final ObjectId ACTOR = new ObjectId();
    private static final String ORG = "tenant-alpha";
    private static final String SESSION = "a".repeat(64);
    private static final String VALID = "{\"schemaVersion\":1,\"trigger\":\"MANUAL\",\"tasks\":["
            + "{\"taskId\":\"step_1\",\"nextTaskId\":null,\"type\":\"WAIT\",\"parameters\":{\"duration\":1000}}]}";
    private final AuthProperties auth = new AuthProperties();
    private final AuthSessionService sessions = mock(AuthSessionService.class);
    private final UserAuthService users = mock(UserAuthService.class);
    private final OrganizationMembershipService membership = mock(OrganizationMembershipService.class);
    private final OrganizationRepository organizations = mock(OrganizationRepository.class);
    private final AiProposalValidationService service = mock(AiProposalValidationService.class);
    private final SensitiveRequestAuditInterceptor.Writer writer = mock(SensitiveRequestAuditInterceptor.Writer.class);
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        var session = new AuthSession();
        session.setId(SESSION);
        session.setUserId(ACTOR);
        session.setActiveOrganizationId(ORG);
        session.setAuthenticationProtocol(AuthenticationProtocol.OIDC_ID_TOKEN_V1);
        session.setAuthenticationGrantEpoch("00000000-0000-0000-0000-000000000001");
        var user = new UserAccount();
        user.setId(ACTOR);
        user.setSignInMethod(SignInMethod.OAUTH);
        user.setAuthenticationProtocol(AuthenticationProtocol.OIDC_ID_TOKEN_V1);
        user.setAuthenticationGrantEpoch("00000000-0000-0000-0000-000000000001");
        when(sessions.readSessionTokenFromCookie(any())).thenReturn(Optional.of("fixture-cookie"));
        when(sessions.requireValidSession("fixture-cookie")).thenReturn(session);
        when(users.requireUser(session)).thenReturn(user);
        when(organizations.existsById(ORG)).thenReturn(true);
        when(writer.record(any(), any(), anyString(), anyString())).thenReturn(Result.COMMITTED);
        mvc = MockMvcBuilders.standaloneSetup(new AiProposalValidationController(auth, service))
                .addFilters(new SessionOrganizationContextFilter(sessions, users, membership, organizations))
                .addInterceptors(new SensitiveRequestAuditInterceptor(auth, writer)).build();
    }

    @Test
    void realHandlerAuditsBeforeRawBodyValidationAndReturnsClosedProjection() throws Exception {
        var persisted = new AtomicBoolean();
        when(writer.record(Route.AI_PROPOSAL_VALIDATION, ACTOR, ORG, SESSION)).thenAnswer(call -> {
            persisted.set(true);
            return Result.COMMITTED;
        });
        when(service.validate(eq("wf-1"), eq(7), any(byte[].class))).thenAnswer(call -> {
            assertTrue(persisted.get());
            assertArrayEquals(VALID.getBytes(StandardCharsets.UTF_8), call.getArgument(2));
            var projection = new AiDraftProposalParser(AiDraftProposalParser.Limits.defaults())
                    .parse(call.getArgument(2)).flatMap(AiProposalPreviewProjection::fromCandidate).orElseThrow();
            return new AiProposalValidationStore.Validated(projection);
        });
        mvc.perform(post("/workflows/wf-1/ai-proposal-validation").param("draftVersion","7")
                        .contentType(MediaType.APPLICATION_JSON).content(VALID))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(content().json(VALID, true));
        verify(writer).record(Route.AI_PROPOSAL_VALIDATION, ACTOR, ORG, SESSION);
        verifyNoMoreInteractions(writer);
        verify(service).validate(eq("wf-1"), eq(7), any(byte[].class));
    }

    @Test
    void auditFailureAndMissingSessionCannotReadOrValidate() throws Exception {
        when(writer.record(Route.AI_PROPOSAL_VALIDATION, ACTOR, ORG, SESSION)).thenReturn(Result.UNAVAILABLE);
        mvc.perform(post("/workflows/wf-1/ai-proposal-validation").param("draftVersion","7")
                        .contentType(MediaType.APPLICATION_JSON).content(VALID))
                .andExpect(status().isServiceUnavailable());
        verifyNoInteractions(service);
        when(sessions.readSessionTokenFromCookie(any())).thenReturn(Optional.empty());
        mvc.perform(post("/workflows/wf-1/ai-proposal-validation").param("draftVersion","7")
                        .contentType(MediaType.APPLICATION_JSON).content(VALID))
                .andExpect(status().isUnauthorized());
        verify(writer).record(Route.AI_PROPOSAL_VALIDATION, ACTOR, ORG, SESSION);
        verifyNoMoreInteractions(writer);
    }

    @Test
    void duplicateKeysReachStrictParserUnchangedAndDeniedScopeHasFixedResult() throws Exception {
        String duplicate = "{\"schemaVersion\":1,\"schemaVersion\":1}";
        when(service.validate(eq("wf-1"), eq(7), any(byte[].class))).thenAnswer(call -> {
            assertArrayEquals(duplicate.getBytes(StandardCharsets.UTF_8), call.getArgument(2));
            return AiProposalValidationStore.Invalid.INSTANCE;
        });
        mvc.perform(post("/workflows/wf-1/ai-proposal-validation").param("draftVersion","7")
                        .contentType(MediaType.APPLICATION_JSON).content(duplicate))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().json("{\"message\":\"The supplied proposal does not match the supported review schema.\"}"));
        when(service.validate(eq("foreign"), eq(7), any(byte[].class))).thenReturn(AiProposalValidationStore.Denied.INSTANCE);
        mvc.perform(post("/workflows/foreign/ai-proposal-validation").param("draftVersion","7")
                        .contentType(MediaType.APPLICATION_JSON).content(duplicate))
                .andExpect(status().isNotFound())
                .andExpect(content().json("{\"message\":\"Proposal validation unavailable for this saved draft.\"}"));
    }

    @Test
    void excessBytesUnsupportedEncodingAndUnrecognizedQueryNeverInvokeService() throws Exception {
        mvc.perform(post("/workflows/wf-1/ai-proposal-validation").param("draftVersion","7")
                        .contentType(MediaType.APPLICATION_JSON).content("x".repeat(8193)))
                .andExpect(status().isPayloadTooLarge());
        mvc.perform(post("/workflows/wf-1/ai-proposal-validation").param("draftVersion","7")
                        .contentType(MediaType.APPLICATION_JSON).header("Content-Encoding","gzip").content(VALID))
                .andExpect(status().isUnsupportedMediaType());
        mvc.perform(post("/workflows/wf-1/ai-proposal-validation").param("draftVersion","7","8")
                        .contentType(MediaType.APPLICATION_JSON).content(VALID))
                .andExpect(status().isNotFound());
        mvc.perform(post("/workflows/wf-1/ai-proposal-validation").param("draftVersion","7")
                        .param("providerUrl","do-not-use").contentType(MediaType.APPLICATION_JSON).content(VALID))
                .andExpect(status().isNotFound());
        mvc.perform(post("/workflows/wf-1/ai-proposal-validation;alias=yes").param("draftVersion","7")
                        .contentType(MediaType.APPLICATION_JSON).content(VALID))
                .andExpect(status().isNotFound());
        verifyNoInteractions(service);
    }

    @Test
    void unknownLengthStreamIsStillBoundedBeforeServiceAndDemoDeniesValidation() {
        var controller = new AiProposalValidationController(auth, service);
        var request = new MockHttpServletRequest() {
            @Override public long getContentLengthLong() { return -1L; }
        };
        request.setRequestURI("/workflows/wf-1/ai-proposal-validation");
        request.setContentType(MediaType.APPLICATION_JSON_VALUE);
        request.addParameter("draftVersion","7");
        request.setContent("x".repeat(8193).getBytes(StandardCharsets.UTF_8));
        AuthContext.set(ACTOR, SESSION, false);
        OrganizationContext.setOrganizationId(ORG);
        try {
            assertEquals(413, controller.validate("wf-1", request).getStatusCode().value());
            auth.setMode(AuthMode.DEMO);
            assertEquals(404, controller.validate("wf-1", request).getStatusCode().value());
        } finally {
            AuthContext.clear();
            OrganizationContext.clear();
        }
        verifyNoInteractions(service);
    }
}
