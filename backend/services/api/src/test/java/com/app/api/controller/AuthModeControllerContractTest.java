package com.app.api.controller;

import com.app.api.config.AuthProperties;
import com.app.api.config.GlobalExceptionHandler;
import com.app.api.context.SessionOrganizationContextFilter;
import com.app.api.dto.AuthMeResponse;
import com.app.api.service.auth.*;
import com.app.common.auth.AuthMode;
import com.app.common.auth.SignInMethod;
import com.app.common.auth.AuthenticationProtocol;
import com.app.common.entity.AuthSession;
import com.app.common.entity.UserAccount;
import com.app.persistence.repository.*;
import jakarta.servlet.FilterChain;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AuthModeControllerContractTest {
    private final AuthProperties properties = new AuthProperties();
    private final OAuthSignInService oauth = mock(OAuthSignInService.class);
    private final DemoSignInService demos = mock(DemoSignInService.class);
    private final UserAccountRepository accounts = mock(UserAccountRepository.class);
    private final OrganizationRepository organizations = mock(OrganizationRepository.class);
    private final OrganizationMembershipService memberships = mock(OrganizationMembershipService.class);
    private final OrganizationMembershipRepository membershipRepository = mock(OrganizationMembershipRepository.class);
    private final AuthSessionService sessions = mock(AuthSessionService.class);
    private final UserAuthService users = new UserAuthService(accounts, organizations, memberships, properties,
            mock(com.app.api.service.WorkflowSourceWriteGuard.class), mock(AuthSessionRepository.class), java.util.Optional.empty());

    private MockMvc mvc(UserAuthService auth) {
        return MockMvcBuilders.standaloneSetup(new AuthController(
                properties, oauth, demos, new SignInOptionsService(properties), auth, sessions,
                membershipRepository, mock(WorkflowDefinitionRepository.class), new MockEnvironment()))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void oauthModeBlocksEveryDemoRoleBeforeAnyAccountOrSessionAction() throws Exception {
        properties.setMode(AuthMode.OAUTH);
        MockMvc mvc = mvc(users);
        for (String role : new String[]{"admin", "platform-admin", "org-admin", "orgadmin", "user", "member"}) {
            mvc.perform(post("/auth/demo/sign-in").contentType(MediaType.APPLICATION_JSON)
                            .accept(MediaType.APPLICATION_JSON).content("{\"role\":\"" + role + "\"}"))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(post("/auth/demo/sign-in").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(demos, oauth, sessions, accounts, memberships, organizations, membershipRepository);
    }

    @Test
    void explicitDemoModePreservesAdminSignInAndDefaultRole() throws Exception {
        properties.setMode(AuthMode.DEMO);
        UserAuthService auth = mock(UserAuthService.class);
        UserAccount admin = new UserAccount();
        admin.setId(new ObjectId());
        admin.setSignInMethod(SignInMethod.DEMO);
        admin.setPlatformAdmin(true);
        AuthSession session = new AuthSession();
        when(demos.signInAsAdmin()).thenReturn(admin);
        when(sessions.startSession(any(), any(), eq(admin), eq("platform-admin-org"))).thenReturn(session);
        when(auth.buildMeResponse(admin, session)).thenReturn(AuthMeResponse.builder().platformAdmin(true).build());
        mvc(auth).perform(post("/auth/demo/sign-in").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk()).andExpect(jsonPath("$.platformAdmin").value(true));
        verify(demos).signInAsAdmin();
        verify(sessions).startSession(any(), any(), eq(admin), eq("platform-admin-org"));
    }

    @Test
    void oldDemoAdminCannotUseMeSwitchOrganizationOrProtectedRouteInOauthMode() throws Exception {
        properties.setMode(AuthMode.OAUTH);
        UserAccount stale = new UserAccount();
        stale.setId(new ObjectId());
        stale.setSignInMethod(SignInMethod.DEMO);
        stale.setPlatformAdmin(true);
        AuthSession session = new AuthSession();
        session.setId("synthetic-session");
        session.setUserId(stale.getId());
        when(accounts.findById(stale.getId())).thenReturn(Optional.of(stale));
        when(sessions.readSessionTokenFromCookie(any())).thenReturn(Optional.of("synthetic-token"));
        when(sessions.requireValidSession("synthetic-token")).thenReturn(session);

        MockMvc mvc = mvc(users);
        mvc.perform(get("/auth/me").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/auth/session/organization").contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON).content("{\"organizationId\":\"foreign-org\"}"))
                .andExpect(status().isUnauthorized());

        var filter = new SessionOrganizationContextFilter(sessions, users, memberships, organizations);
        var response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);
        filter.doFilter(new MockHttpServletRequest("GET", "/admin/organizations"), response, chain);
        assertEquals(401, response.getStatus());
        verifyNoInteractions(chain, memberships, organizations, membershipRepository);
        verify(sessions, never()).switchActiveOrganization(any(), any(), any(), anyBoolean());
        verify(sessions, never()).writeSessionCookie(any(), any());
    }

    @Test
    void signInAndCancelledCallbackDoNotCacheOrForwardBrowserProofParameters() throws Exception {
        properties.setMode(AuthMode.OAUTH);
        properties.getOauth().setClientId("synthetic-client");
        properties.getOauth().setClientSecret("synthetic-secret");
        when(oauth.buildAuthorizationRedirect(any())).thenReturn("https://accounts.google.com/synthetic");
        var mvc = mvc(users);
        mvc.perform(get("/auth/sign-in")).andExpect(status().is3xxRedirection())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"));
        mvc.perform(get("/auth/callback").param("state", "synthetic-state")).andExpect(status().is3xxRedirection())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"));
        verify(oauth).clearSignInCookies(any());
        verify(oauth, never()).exchangeCodeAndFetchProfile(any(), any(), any(), any());
        verifyNoInteractions(accounts, sessions);
    }

    @Test
    void oauthAccountRetainsAccessThroughExistingAuthenticatedEntryPoints() throws Exception {
        properties.setMode(AuthMode.OAUTH);
        properties.getOauth().setClientId("synthetic-client");
        properties.getOauth().setClientSecret("synthetic-secret");
        UserAccount admin = new UserAccount();
        admin.setId(new ObjectId());
        admin.setSignInMethod(SignInMethod.OAUTH);
        admin.setAuthenticationProtocol(AuthenticationProtocol.OIDC_ID_TOKEN_V1);
        admin.setAuthenticationGrantEpoch("00000000-0000-0000-0000-000000000001");
        admin.setProviderUserId("verified-sub");
        admin.setEmail("admin@example.com");
        admin.setOauthEmailVerified(true);
        properties.setPlatformAdminIdentities(java.util.List.of("verified-sub=admin@example.com"));
        admin.setPlatformAdmin(true);
        AuthSession session = new AuthSession();
        session.setId("synthetic-oauth-session");
        session.setUserId(admin.getId());
        session.setAuthenticationProtocol(AuthenticationProtocol.OIDC_ID_TOKEN_V1);
        session.setAuthenticationGrantEpoch(admin.getAuthenticationGrantEpoch());
        when(accounts.findById(admin.getId())).thenReturn(Optional.of(admin));
        when(sessions.readSessionTokenFromCookie(any())).thenReturn(Optional.of("synthetic-oauth-token"));
        when(sessions.requireValidSession("synthetic-oauth-token")).thenReturn(session);
        when(memberships.listOrganizationsForUser(admin, true)).thenReturn(java.util.List.of());

        mvc(users).perform(get("/auth/me").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk()).andExpect(jsonPath("$.platformAdmin").value(true));

        var filter = new SessionOrganizationContextFilter(sessions, users, memberships, organizations);
        var request = new MockHttpServletRequest("GET", "/admin/organizations");
        var response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);
        filter.doFilter(request, response, chain);
        verify(chain).doFilter(request, response);
        assertEquals(200, response.getStatus());

        // A server grant mismatch rejects a still-present cookie immediately.
        session.setAuthenticationGrantEpoch("00000000-0000-0000-0000-000000000002");
        mvc(users).perform(get("/auth/me").accept(MediaType.APPLICATION_JSON)).andExpect(status().isUnauthorized());
        session.setAuthenticationGrantEpoch(admin.getAuthenticationGrantEpoch());

        // The same existing session loses platform authority as soon as the configured identity is removed.
        properties.setPlatformAdminIdentities(java.util.List.of());
        var denied = new MockHttpServletResponse();
        FilterChain deniedChain = mock(FilterChain.class);
        filter.doFilter(new MockHttpServletRequest("GET", "/admin/organizations"), denied, deniedChain);
        assertEquals(401, denied.getStatus());
        verifyNoInteractions(deniedChain);
    }
}
