package com.app.api.controller;

import com.app.api.config.properties.WorkflowSecurityProperties;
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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Callback checks for the connector OAuth flow: the browser must hold the initiating user's session (login CSRF
 * defence), and a managed client must use only the platform (SYSTEM) definition, never an organization override.
 */
class ConnectorOAuthCallbackSessionBindingTest {

    private static final String STATE_ID = "state-1";
    private static final String SYSTEM_TOKEN_URL = "https://93.184.216.34/token";
    private static final String ORG_TOKEN_URL = "https://198.51.100.7/attacker-token";

    private ConnectorRegistry connectorRegistry;
    private OAuthStateRepository stateRepository;
    private AuthSessionService authSessionService;
    private RestTemplate restTemplate;
    private IntegrationCredentialService credentialService;
    private ConnectorOAuthPlatformService platformOAuthService;
    private ConnectorOAuthController controller;
    private final ObjectId initiator = new ObjectId();

    @BeforeEach
    void setUp() {
        connectorRegistry = mock(ConnectorRegistry.class);
        stateRepository = mock(OAuthStateRepository.class);
        authSessionService = mock(AuthSessionService.class);
        restTemplate = mock(RestTemplate.class);
        credentialService = mock(IntegrationCredentialService.class);
        platformOAuthService = mock(ConnectorOAuthPlatformService.class);
        controller = new ConnectorOAuthController(
                connectorRegistry,
                mock(OrganizationRepository.class),
                new MockEnvironment(),
                platformOAuthService,
                credentialService,
                stateRepository,
                restTemplate,
                mock(EncryptionService.class),
                mock(OrganizationAccess.class),
                authSessionService,
                new WorkflowSecurityProperties());
        when(stateRepository.findById(STATE_ID)).thenReturn(Optional.of(pendingState()));
    }

    @Test
    void callback_rejectsSessionOfAnotherUserWithoutExchangingCode() {
        AuthSession otherUserSession = session(new ObjectId());
        when(authSessionService.readSessionTokenFromCookie(any(HttpServletRequest.class)))
                .thenReturn(Optional.of("raw-token"));
        when(authSessionService.findValidSession("raw-token")).thenReturn(Optional.of(otherUserSession));

        RedirectView redirect = controller.callback("code-1", STATE_ID, new MockHttpServletRequest());

        assertThat(redirect.getUrl()).contains("status=error");
        verify(stateRepository).deleteById(STATE_ID);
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

    private static AuthSession session(ObjectId userId) {
        AuthSession session = new AuthSession();
        session.setId("hash");
        session.setUserId(userId);
        session.setExpiresAt(Instant.now().plusSeconds(600));
        return session;
    }
}
