package com.app.api.controller;

import com.app.api.config.ExternalTestShareLandingConfiguration;
import com.app.api.config.ExternalTestShareTransportFilter;
import com.app.api.config.WebConfig;
import com.app.api.config.properties.ExternalTestShareLandingProperties;
import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.api.context.SessionOrganizationContextFilter;
import com.app.api.policy.edge.OriginCheckFilter;
import com.app.api.policy.ratelimit.PropertiesRateLimitPolicyResolver;
import com.app.api.policy.ratelimit.RateLimitDecision;
import com.app.api.policy.ratelimit.RateLimitFilter;
import com.app.api.policy.ratelimit.RateLimitProperties;
import com.app.api.policy.ratelimit.RateLimiter;
import com.app.api.service.auth.AuthSessionService;
import com.app.api.service.auth.OrganizationMembershipService;
import com.app.api.service.auth.UserAuthService;
import com.app.api.service.form.FormPublicOrchestrationService;
import com.app.common.model.form.FormFieldType;
import com.app.common.model.form.FormLayoutMode;
import com.app.common.model.trigger.FormEnvironment;
import com.app.persistence.admission.ExternalTestFormLandingReader;
import com.app.persistence.repository.OrganizationRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.ServletInputStream;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.Ordered;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ExternalTestShareLandingMvcTest {
    private static final String ORIGIN = "https://app.example";
    private static final String PATH = "/rest/forms/public/test-share/landing/intake";
    private static final String BEARER = "A".repeat(43);
    private static final String AUTH = "TestFormShare " + BEARER;
    private final ExternalTestFormLandingReader reader = mock(ExternalTestFormLandingReader.class);
    private final AuthSessionService sessions = mock(AuthSessionService.class);
    private final UserAuthService users = mock(UserAuthService.class);
    private final OrganizationMembershipService memberships = mock(OrganizationMembershipService.class);
    private final OrganizationRepository organizations = mock(OrganizationRepository.class);
    private final FormPublicOrchestrationService existing = mock(FormPublicOrchestrationService.class);
    private final RateLimiter limiter = mock(RateLimiter.class);
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        var security = new WorkflowSecurityProperties();
        security.getCors().setAllowedOrigins(List.of("https://partner.example"));
        var cors = new WebConfig().corsFilterRegistrationBean(security);
        var props = new ExternalTestShareLandingProperties();
        props.setPublicOrigin(ORIGIN);
        var transport = new ExternalTestShareLandingConfiguration().externalTestShareTransportFilter(props);
        assertEquals(Ordered.HIGHEST_PRECEDENCE, transport.getOrder());
        assertEquals(Ordered.HIGHEST_PRECEDENCE + 1, cors.getOrder());
        var rate = new RateLimitProperties();
        var resolver = new PropertiesRateLimitPolicyResolver(rate);
        when(limiter.tryConsume(anyString(), anyString())).thenReturn(RateLimitDecision.permit());
        mvc = MockMvcBuilders.standaloneSetup(new ExternalTestShareLandingController(reader), new PublicFormController(existing))
                .addFilters(transport.getFilter(), cors.getFilter(),
                        new RateLimitFilter(rate, resolver, limiter, new ObjectMapper(), null),
                        new OriginCheckFilter(true, "workflow", security.getAllowedOrigins(), new ObjectMapper()),
                        new SessionOrganizationContextFilter(sessions, users, memberships, organizations)).build();
    }

    @Test
    void actualControllerChainDeliversOnlyTypedViewWithExplicitHeaderAndNoCookies() throws Exception {
        var field = new ExternalTestFormLandingReader.Field("email", FormFieldType.EMAIL, "Email", null,
                true, null, null, null, null, null, List.of(), true, null);
        var view = new ExternalTestFormLandingReader.Landing(ExternalTestFormLandingReader.Phase.LANDING,
                "Draft", new ExternalTestFormLandingReader.Page("page", "Test", "<p>Welcome</p>",
                "Next", FormLayoutMode.STACK, List.of(field)));
        when(reader.read("intake", BEARER)).thenReturn(new ExternalTestFormLandingReader.Result(
                ExternalTestFormLandingReader.Status.AVAILABLE, view));
        mvc.perform(valid()).andExpect(status().isOk()).andExpect(jsonPath("$.phase").value("LANDING"))
                .andExpect(jsonPath("$.page.fields[0].key").value("email"))
                .andExpect(jsonPath("$.page.fields[0].pii").value(true))
                .andExpect(jsonPath("$.sessionToken").doesNotExist())
                .andExpect(jsonPath("$.executionId").doesNotExist())
                .andExpect(content().string(not(containsString(BEARER))))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(header().string("Cross-Origin-Resource-Policy", "same-origin"))
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
        verify(reader).read("intake", BEARER);
        verify(limiter).tryConsume(eq("test-share-landing"), argThat(key -> !key.contains(BEARER) && !key.contains("intake")));
        verifyNoInteractions(sessions, users, memberships, organizations, existing);
    }

    @Test
    void sameOriginHeaderAcceptedButAllowlistedCrossOriginAndPreflightNeverReachReader() throws Exception {
        when(reader.read("intake", BEARER)).thenReturn(new ExternalTestFormLandingReader.Result(
                ExternalTestFormLandingReader.Status.DENIED, null));
        mvc.perform(valid().header("Origin", ORIGIN).header("Sec-Fetch-Site", "same-origin"))
                .andExpect(status().isNotFound()).andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
        verify(reader).read("intake", BEARER);
        clearInvocations(reader);
        mvc.perform(valid().header("Origin", "https://partner.example"))
                .andExpect(status().isForbidden()).andExpect(header().doesNotExist("Access-Control-Allow-Origin"))
                .andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(secure(options(PATH)).header("Origin", "https://partner.example")
                        .header("Access-Control-Request-Method", "GET").header("Access-Control-Request-Headers", "Authorization"))
                .andExpect(status().isMethodNotAllowed()).andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
        mvc.perform(valid().header("Sec-Fetch-Site", "same-site")).andExpect(status().isForbidden());
        mvc.perform(valid().header("Referer", ORIGIN + "/f/intake")).andExpect(status().isForbidden());
        mvc.perform(valid().header("Origin", ORIGIN, ORIGIN)).andExpect(status().isForbidden());
        verifyNoInteractions(reader, sessions, existing);
    }

    @Test
    void malformedTransportAndAmbientSessionCannotReachReader() throws Exception {
        mvc.perform(secure(get(PATH))).andExpect(status().isUnauthorized());
        mvc.perform(secure(get(PATH)).header("Authorization", "Bearer " + BEARER)).andExpect(status().isUnauthorized());
        mvc.perform(secure(get(PATH)).header("Authorization", AUTH, AUTH)).andExpect(status().isUnauthorized());
        mvc.perform(secure(get(PATH)).header("Authorization", "TestFormShare " + "A".repeat(42) + "B"))
                .andExpect(status().isUnauthorized());
        mvc.perform(valid().queryParam("token", BEARER)).andExpect(status().isBadRequest())
                .andExpect(content().string(not(containsString(BEARER))));
        mvc.perform(valid().content("x")).andExpect(status().isBadRequest());
        mvc.perform(valid().header("Transfer-Encoding", "chunked")).andExpect(status().isBadRequest());
        mvc.perform(valid().header("Content-Length", "0", "0")).andExpect(status().isBadRequest());
        mvc.perform(valid().cookie(new Cookie("workflow", "synthetic-session"))).andExpect(status().isForbidden());
        mvc.perform(secure(head(PATH)).header("Authorization", AUTH)).andExpect(status().isMethodNotAllowed());
        mvc.perform(secure(post(PATH)).header("Authorization", AUTH)).andExpect(status().isMethodNotAllowed());
        mvc.perform(secure(get("/rest/forms/public/test-share/landing/" + "a".repeat(129))).header("Authorization", AUTH))
                .andExpect(status().isNotFound());
        mvc.perform(get(PATH).contextPath("/rest").header("Host", "app.example").header("Authorization", AUTH)
                        .header("X-Forwarded-Proto", "https"))
                .andExpect(status().isServiceUnavailable()).andExpect(header().string("Cache-Control", "no-store"));
        verifyNoInteractions(reader, sessions, existing);
    }

    @Test
    void undeclaredStreamIsNeverReadOnApplicationThread() throws Exception {
        var request = new MockHttpServletRequest("GET", PATH) {
            @Override public ServletInputStream getInputStream() {
                throw new AssertionError("Transport must never synchronously drain an undeclared GET body");
            }
            @Override public long getContentLengthLong() { return -1; }
        };
        request.setContextPath("/rest");
        request.setSecure(true);
        request.setScheme("https");
        request.setServerName("app.example");
        request.setServerPort(443);
        request.addHeader("Host", "app.example");
        request.addHeader("Authorization", AUTH);
        var response = new MockHttpServletResponse();
        var entered = new AtomicBoolean();
        new ExternalTestShareTransportFilter(ORIGIN).doFilter(request, response, (req, res) -> {
            entered.set(true);
            assertEquals(BEARER, ExternalTestShareTransportFilter.acceptedBearer(request, "intake"));
        });
        assertTrue(entered.get());
        assertNull(ExternalTestShareTransportFilter.acceptedBearer(request, "intake"));
        assertEquals("no-store", response.getHeader("Cache-Control"));
    }

    @Test
    void rateDeniedOrFailedAndUncertainReadsReturnNoPageAndFixedErrors() throws Exception {
        when(limiter.tryConsume(eq("test-share-landing"), anyString())).thenReturn(RateLimitDecision.deny(1));
        mvc.perform(valid()).andExpect(status().isTooManyRequests())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"));
        verifyNoInteractions(reader);
        when(limiter.tryConsume(eq("test-share-landing"), anyString())).thenReturn(RateLimitDecision.permit());
        when(reader.read("intake", BEARER)).thenReturn(
                new ExternalTestFormLandingReader.Result(ExternalTestFormLandingReader.Status.UNAVAILABLE, null),
                new ExternalTestFormLandingReader.Result(ExternalTestFormLandingReader.Status.RECONCILIATION_REQUIRED, null))
                .thenThrow(new IllegalStateException(BEARER));
        for (int i = 0; i < 3; i++) {
            mvc.perform(valid()).andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.message").value("External TEST form unavailable."))
                    .andExpect(jsonPath("$.page").doesNotExist())
                    .andExpect(content().string(not(containsString(BEARER))))
                    .andExpect(header().string("Cache-Control", "no-store"));
        }
    }

    @Test
    void existingPublishedAndInternalTestRoutesRemainOnExistingService() throws Exception {
        mvc.perform(secure(get("/rest/forms/public/intake"))).andExpect(status().isOk());
        mvc.perform(secure(get("/rest/forms/public/test/intake"))).andExpect(status().isOk());
        mvc.perform(secure(get("/rest/forms/public/test-share"))).andExpect(status().isOk());
        mvc.perform(secure(post("/rest/forms/public/test-share/submit")).contentType("application/json").content("{\"answers\":{}}"))
                .andExpect(status().isOk());
        verify(existing).getPublicForm("intake", FormEnvironment.PROD);
        verify(existing).getPublicForm("test-share", FormEnvironment.PROD);
        verify(existing).submitLanding(eq("test-share"), eq(FormEnvironment.PROD), any());
        verify(existing).getPublicForm(eq("intake"), eq(FormEnvironment.TEST), any());
        verifyNoInteractions(reader);
    }

    private static MockHttpServletRequestBuilder valid() {
        return secure(get(PATH)).header("Authorization", AUTH);
    }
    private static MockHttpServletRequestBuilder secure(MockHttpServletRequestBuilder builder) {
        return builder.contextPath("/rest").header("Host", "app.example").with(request -> {
            request.setSecure(true);
            request.setScheme("https");
            request.setServerName("app.example");
            request.setServerPort(443);
            return request;
        });
    }
}
