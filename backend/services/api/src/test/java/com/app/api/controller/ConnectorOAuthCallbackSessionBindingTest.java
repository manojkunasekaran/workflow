package com.app.api.controller;

import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.api.config.AuthProperties;
import com.app.api.service.auth.UserAuthService;
import com.app.api.service.auth.OrganizationMembershipService;
import com.app.common.auth.AuthMode;
import com.app.common.auth.SignInMethod;
import com.app.common.auth.AuthenticationProtocol;
import com.app.common.entity.UserAccount;
import com.app.common.exception.AccessDeniedException;
import com.app.persistence.repository.UserAccountRepository;
import com.app.api.context.AuthContext;
import com.app.common.entity.IntegrationCredential;
import com.app.api.service.ConnectorOAuthPlatformService;
import com.app.api.service.IntegrationCredentialService;
import com.app.api.service.auth.AuthSessionService;
import com.app.api.service.organization.OrganizationAccess;
import com.app.api.oauth.OAuthClientCredentials;
import com.app.common.connector.ConnectorManifest;
import com.app.common.connector.ConnectorScope;
import com.app.common.connector.OAuth2Config;
import com.app.common.entity.AuthSession;
import com.app.common.entity.OAuthState;
import com.app.crypto.util.EncryptionService;
import com.app.persistence.connector.ConnectorRegistry;
import com.app.persistence.repository.OAuthStateRepository;
import com.app.persistence.repository.OrganizationRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpMethod;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.servlet.view.RedirectView;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Callback checks for the connector OAuth flow: the browser must hold the initiating user's session (login CSRF
 * defence), and a managed client must use only the platform (SYSTEM) definition, never an organization override.
 */
@ExtendWith(OutputCaptureExtension.class)
class ConnectorOAuthCallbackSessionBindingTest {

    private static final String STATE_ID = "state-1";
    private static final String EPOCH = "00000000-0000-0000-0000-000000000001";
    private static final String SYSTEM_TOKEN_URL = "https://93.184.216.34/token";
    private static final String ORG_TOKEN_URL = "https://198.51.100.7/attacker-token";

    private ConnectorRegistry connectorRegistry;
    private OAuthStateRepository stateRepository;
    private AuthSessionService authSessionService;
    private RestTemplate restTemplate;
    private IntegrationCredentialService credentialService;
    private ConnectorOAuthPlatformService platformOAuthService;
    private ConnectorOAuthController controller;
    private OrganizationAccess organizationAccess;
    private OrganizationRepository organizationRepository;
    private UserAccountRepository userAccountRepository;
    private OrganizationMembershipService membershipService;
    private AuthProperties authProperties;
    private final ObjectId initiator = new ObjectId();

    @BeforeEach
    void setUp() {
        connectorRegistry = mock(ConnectorRegistry.class);
        stateRepository = mock(OAuthStateRepository.class);
        authSessionService = mock(AuthSessionService.class);
        restTemplate = mock(RestTemplate.class);
        credentialService = mock(IntegrationCredentialService.class);
        platformOAuthService = mock(ConnectorOAuthPlatformService.class);
        organizationAccess = mock(OrganizationAccess.class);
        organizationRepository = mock(OrganizationRepository.class);
        userAccountRepository = mock(UserAccountRepository.class);
        membershipService = mock(OrganizationMembershipService.class);
        authProperties = new AuthProperties();
        authProperties.setMode(AuthMode.OAUTH);
        authProperties.getOauth().setClientId("synthetic-client");
        authProperties.getOauth().setClientSecret("synthetic-secret");
        controller = new ConnectorOAuthController(
                connectorRegistry,
                organizationRepository,
                new MockEnvironment(),
                platformOAuthService,
                credentialService,
                stateRepository,
                restTemplate,
                mock(EncryptionService.class),
                organizationAccess,
                authSessionService,
                new UserAuthService(userAccountRepository, organizationRepository, membershipService, authProperties,
                        mock(com.app.api.service.WorkflowSourceWriteGuard.class),
                        mock(com.app.persistence.repository.AuthSessionRepository.class), java.util.Optional.empty()),
                membershipService,
                new WorkflowSecurityProperties());
        when(stateRepository.findById(STATE_ID)).thenReturn(Optional.of(pendingState()));
        when(userAccountRepository.findById(initiator)).thenReturn(Optional.of(account(SignInMethod.OAUTH)));
        when(organizationRepository.existsById("org-1")).thenReturn(true);
        when(stateRepository.deleteByIdAndInitiatingUserIdAndOrganizationIdAndConnectorIdAndExpiresAtAfter(
                eq(STATE_ID), eq(initiator.toHexString()), eq("org-1"), eq("slack"), any(Instant.class))).thenReturn(1L);
    }

    @Test
    void callback_rejectsSessionOfAnotherUserWithoutExchangingCode() {
        AuthSession otherUserSession = session(new ObjectId());
        when(authSessionService.readSessionTokenFromCookie(any(HttpServletRequest.class)))
                .thenReturn(Optional.of("raw-token"));
        when(authSessionService.findValidSession("raw-token")).thenReturn(Optional.of(otherUserSession));

        RedirectView redirect = controller.callback("code-1", STATE_ID, new MockHttpServletRequest());

        assertThat(redirect.getUrl()).contains("status=error");
        assertStateNotConsumed();
        verifyNoInteractions(restTemplate, credentialService);
    }

    @Test
    void callback_rejectsMissingSessionWithoutExchangingCode() {
        when(authSessionService.readSessionTokenFromCookie(any(HttpServletRequest.class)))
                .thenReturn(Optional.empty());

        RedirectView redirect = controller.callback("code-1", STATE_ID, new MockHttpServletRequest());

        assertThat(redirect.getUrl()).contains("status=error");
        verifyNoInteractions(restTemplate, credentialService);
    }

    @Test
    void managedClientExchangesOnlyWithSystemTokenUrlAndIgnoresOrganizationOverride() {
        bindSessionToInitiator();
        when(connectorRegistry.findById("slack", null)).thenReturn(Optional.of(definition(ConnectorScope.SYSTEM, SYSTEM_TOKEN_URL)));
        when(connectorRegistry.findById("slack", "org-1")).thenReturn(Optional.of(definition(ConnectorScope.ORGANIZATION, ORG_TOKEN_URL)));
        when(platformOAuthService.resolveManagedClient("slack"))
                .thenReturn(Optional.of(new OAuthClientCredentials.Resolved("platform-client", "platform-secret")));

        // The exchange returns null in this mock, so the callback ends in an error redirect after the call.
        RedirectView redirect = controller.callback("code-1", STATE_ID, sessionRequest());

        assertThat(redirect.getUrl()).contains("status=error");
        verify(restTemplate).exchange(eq(URI.create(SYSTEM_TOKEN_URL)), any(HttpMethod.class), any(), eq(Map.class));
        verify(restTemplate, never()).exchange(eq(URI.create(ORG_TOKEN_URL)), any(HttpMethod.class), any(), eq(Map.class));
        verify(connectorRegistry, never()).findById("slack", "org-1");
    }

    @Test
    void tokenUrlToPrivateAddressIsRefusedBeforeAnySecretIsSent() {
        bindSessionToInitiator();
        when(connectorRegistry.findById("slack", null))
                .thenReturn(Optional.of(definition(ConnectorScope.SYSTEM, "https://10.0.0.5/token")));
        when(platformOAuthService.resolveManagedClient("slack"))
                .thenReturn(Optional.of(new OAuthClientCredentials.Resolved("platform-client", "platform-secret")));

        RedirectView redirect = controller.callback("code-1", STATE_ID, sessionRequest());

        assertThat(redirect.getUrl()).contains("status=error");
        verifyNoInteractions(restTemplate, credentialService);
    }


    @Test
    void invalidProviderResponseAndThrownFailureDoNotDiscloseSecrets(CapturedOutput output) {
        String marker = "synthetic-oauth-provider-secret-73";
        prepareManagedCallback();
        when(restTemplate.exchange(eq(URI.create(SYSTEM_TOKEN_URL)), any(HttpMethod.class), any(), eq(Map.class)))
                .thenReturn(ResponseEntity.ok(Map.of("refresh_token", marker, "error", "injected\n" + marker)))
                .thenThrow(new IllegalStateException(marker));
        RedirectView invalid = controller.callback("code-1", STATE_ID, sessionRequest());
        RedirectView failed = controller.callback("code-2", STATE_ID, sessionRequest());
        assertThat(invalid.getUrl()).contains("status=error").doesNotContain(marker);
        assertThat(failed.getUrl()).contains("status=error").doesNotContain(marker);
        assertThat(output.getAll()).doesNotContain(marker, "code-1", "code-2", "platform-secret");
        verifyNoInteractions(credentialService);
    }

    @Test
    void verifiedCallbackUsesBoundPersonalCreationAndDoesNotForwardTokenToGenericVerify(CapturedOutput output) {
        String marker = "synthetic-oauth-verification-secret-74";
        prepareManagedCallback();
        when(restTemplate.exchange(eq(URI.create(SYSTEM_TOKEN_URL)), any(HttpMethod.class), any(), eq(Map.class)))
                .thenReturn(ResponseEntity.ok(Map.of("access_token", marker)));
        IntegrationCredential saved = new IntegrationCredential();
        saved.setId("synthetic-credential-id-75");
        when(credentialService.createOAuthCredential(any(IntegrationCredential.class))).thenAnswer(call -> {
            IntegrationCredential candidate = call.getArgument(0);
            assertThat(candidate.getId()).isNull();
            assertThat(candidate.getUserId()).isEqualTo(initiator.toHexString());
            assertThat(candidate.getOrganizationId()).isEqualTo("org-1");
            assertThat(AuthContext.currentUserIdOrNull()).isEqualTo(initiator);
            return saved;
        });

        RedirectView redirect = controller.callback("code-1", STATE_ID, sessionRequest());

        assertThat(redirect.getUrl()).contains("status=success", saved.getId()).doesNotContain(marker);
        assertThat(output.getAll()).doesNotContain(marker, saved.getId(), "code-1", "platform-secret");
        verify(credentialService).createOAuthCredential(any(IntegrationCredential.class));
        verify(credentialService, never()).verifyConnection(any(String.class));
        assertThat(AuthContext.currentUserIdOrNull()).isNull();
    }

    @Test
    void revokedSessionAfterProviderExchangeDoesNotCreateCredential() {
        prepareManagedCallback();
        when(authSessionService.findValidSession("raw-token"))
                .thenReturn(Optional.of(session(initiator)), Optional.empty());
        when(restTemplate.exchange(eq(URI.create(SYSTEM_TOKEN_URL)), any(HttpMethod.class), any(), eq(Map.class)))
                .thenReturn(ResponseEntity.ok(Map.of("access_token", "synthetic-provider-token")));

        RedirectView redirect = controller.callback("code-1", STATE_ID, sessionRequest());

        assertThat(redirect.getUrl()).contains("status=error");
        verifyNoInteractions(credentialService);
    }

    @Test
    void initiatingAuthorizationDoesNotLogOneTimeStateOrConnectorIdentifier(CapturedOutput output) {
        String connector = "synthetic-oauth-connector-76";
        when(organizationAccess.requireOrganizationId()).thenReturn("org-1");
        when(organizationRepository.existsById("org-1")).thenReturn(true);
        when(connectorRegistry.findById(connector, null)).thenReturn(Optional.of(definition(ConnectorScope.SYSTEM, SYSTEM_TOKEN_URL)));
        when(platformOAuthService.resolveManagedClient(connector))
                .thenReturn(Optional.of(new OAuthClientCredentials.Resolved("platform-client", "platform-secret")));
        AuthContext.set(initiator, "synthetic-session", false);
        RedirectView redirect;
        try {
            redirect = controller.authorizeGet(connector);
        } finally {
            AuthContext.clear();
        }
        ArgumentCaptor<OAuthState> captured = ArgumentCaptor.forClass(OAuthState.class);
        verify(stateRepository).save(captured.capture());
        String state = captured.getValue().getId();
        assertThat(redirect.getUrl()).contains(state);
        assertThat(output.getAll()).doesNotContain(state, connector, "platform-secret", "synthetic-session");
    }


    @Test
    void staleDemoAccountInOAuthModeDoesNotConsumeStateOrCallProvider() {
        bindSessionToInitiator();
        when(userAccountRepository.findById(initiator)).thenReturn(Optional.of(account(SignInMethod.DEMO)));
        RedirectView redirect = controller.callback("code-1", STATE_ID, sessionRequest());
        assertThat(redirect.getUrl()).contains("status=error");
        assertStateNotConsumed();
        verifyNoInteractions(connectorRegistry, membershipService, restTemplate, credentialService);
    }

    @Test
    void removedMembershipAndSwitchedOrganizationDoNotConsumeState() {
        bindSessionToInitiator();
        doThrow(new AccessDeniedException("not a member")).when(membershipService)
                .assertCanAccessOrganization(initiator, "org-1", false);
        assertThat(controller.callback("code-1", STATE_ID, sessionRequest()).getUrl()).contains("status=error");
        AuthSession switched = session(initiator);
        switched.setActiveOrganizationId("org-other");
        when(authSessionService.findValidSession("raw-token")).thenReturn(Optional.of(switched));
        assertThat(controller.callback("code-2", STATE_ID, sessionRequest()).getUrl()).contains("status=error");
        assertStateNotConsumed();
        verify(membershipService).assertCanAccessOrganization(initiator, "org-1", false);
        verifyNoInteractions(connectorRegistry, restTemplate, credentialService);
    }

    @Test
    void alreadyConsumedStateCannotContactProviderEvenWithCurrentAuthority() {
        bindSessionToInitiator();
        when(stateRepository.deleteByIdAndInitiatingUserIdAndOrganizationIdAndConnectorIdAndExpiresAtAfter(
                eq(STATE_ID), eq(initiator.toHexString()), eq("org-1"), eq("slack"), any(Instant.class))).thenReturn(0L);
        assertThat(controller.callback("code-1", STATE_ID, sessionRequest()).getUrl()).contains("status=error");
        verify(membershipService).assertCanAccessOrganization(initiator, "org-1", false);
        verifyNoInteractions(connectorRegistry, restTemplate, credentialService);
    }

    @Test
    void explicitDemoModeWithCurrentMembershipPreservesAuthorizedCallback() {
        authProperties.setMode(AuthMode.DEMO);
        when(userAccountRepository.findById(initiator)).thenReturn(Optional.of(account(SignInMethod.DEMO)));
        prepareManagedCallback();
        assertThat(controller.callback("code-1", STATE_ID, sessionRequest()).getUrl()).contains("status=error");
        // Mock provider returns null, but authorized demo reached the managed exchange.
        verify(membershipService).assertCanAccessOrganization(initiator, "org-1", false);
        verify(restTemplate).exchange(eq(URI.create(SYSTEM_TOKEN_URL)), eq(HttpMethod.POST), any(), eq(Map.class));
    }

    private void assertStateNotConsumed() {
        verify(stateRepository, never()).deleteByIdAndInitiatingUserIdAndOrganizationIdAndConnectorIdAndExpiresAtAfter(
                any(), any(), any(), any(), any());
        verify(stateRepository, never()).deleteById(any());
    }

    private UserAccount account(SignInMethod signInMethod) {
        UserAccount account = new UserAccount();
        account.setId(initiator);
        account.setSignInMethod(signInMethod);
        account.setAuthenticationProtocol(signInMethod == SignInMethod.OAUTH
                ? AuthenticationProtocol.OIDC_ID_TOKEN_V1 : AuthenticationProtocol.DEMO_V1);
        account.setAuthenticationGrantEpoch(signInMethod == SignInMethod.OAUTH ? EPOCH : null);
        return account;
    }

    private void prepareManagedCallback() {
        bindSessionToInitiator();
        when(connectorRegistry.findById("slack", null)).thenReturn(Optional.of(definition(ConnectorScope.SYSTEM, SYSTEM_TOKEN_URL)));
        when(platformOAuthService.resolveManagedClient("slack"))
                .thenReturn(Optional.of(new OAuthClientCredentials.Resolved("platform-client", "platform-secret")));
    }

    private void bindSessionToInitiator() {
        when(authSessionService.readSessionTokenFromCookie(any(HttpServletRequest.class)))
                .thenReturn(Optional.of("raw-token"));
        when(authSessionService.findValidSession("raw-token")).thenReturn(Optional.of(session(initiator)));
    }

    private static MockHttpServletRequest sessionRequest() {
        return new MockHttpServletRequest();
    }

    private static ConnectorManifest definition(ConnectorScope scope, String tokenUrl) {
        OAuth2Config oauth = new OAuth2Config();
        oauth.setAuthorizationUrl("https://93.184.216.34/authorize");
        oauth.setTokenUrl(tokenUrl);
        oauth.setDefaultScopes(List.of("read"));
        ConnectorManifest manifest = new ConnectorManifest();
        manifest.setConnectorId("slack");
        manifest.setDisplayName("Slack");
        manifest.setScope(scope);
        manifest.setOauth2Config(oauth);
        return manifest;
    }

    private OAuthState pendingState() {
        OAuthState state = new OAuthState();
        state.setId(STATE_ID);
        state.setConnectorId("slack");
        state.setOrganizationId("org-1");
        state.setInitiatingUserId(initiator.toHexString());
        state.setExpiresAt(Instant.now().plusSeconds(300));
        return state;
    }

    private AuthSession session(ObjectId userId) {
        AuthSession session = new AuthSession();
        session.setId("hash");
        session.setUserId(userId);
        session.setActiveOrganizationId("org-1");
        session.setExpiresAt(Instant.now().plusSeconds(600));
        boolean oauth = authProperties.getMode() == AuthMode.OAUTH;
        session.setAuthenticationProtocol(oauth ? AuthenticationProtocol.OIDC_ID_TOKEN_V1 : AuthenticationProtocol.DEMO_V1);
        session.setAuthenticationGrantEpoch(oauth ? EPOCH : null);
        return session;
    }
}
