package com.app.api.controller;

import com.app.api.service.ConnectorOAuthPlatformService;
import com.app.api.service.IntegrationCredentialService;
import com.app.api.service.auth.AuthSessionService;
import com.app.api.service.organization.OrganizationAccess;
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
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.servlet.view.RedirectView;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The connector OAuth callback must only complete when the browser holds a session of the user who
 * started the flow (login CSRF defence). Mismatch or missing session must not reach the token exchange.
 */
class ConnectorOAuthCallbackSessionBindingTest {

    private static final String STATE_ID = "state-1";

    private OAuthStateRepository stateRepository;
    private AuthSessionService authSessionService;
    private RestTemplate restTemplate;
    private IntegrationCredentialService credentialService;
    private ConnectorOAuthController controller;
    private final ObjectId initiator = new ObjectId();

    @BeforeEach
    void setUp() {
        stateRepository = mock(OAuthStateRepository.class);
        authSessionService = mock(AuthSessionService.class);
        restTemplate = mock(RestTemplate.class);
        credentialService = mock(IntegrationCredentialService.class);
        controller = new ConnectorOAuthController(
                mock(ConnectorRegistry.class),
                mock(OrganizationRepository.class),
                new MockEnvironment(),
                mock(ConnectorOAuthPlatformService.class),
                credentialService,
                stateRepository,
                restTemplate,
                mock(EncryptionService.class),
                mock(OrganizationAccess.class),
                authSessionService);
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
