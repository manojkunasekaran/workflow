package com.app.api.service.auth;

import com.app.api.oauth.OAuthRefreshLogCapture;
import com.app.api.service.ConnectorOAuthPlatformService;
import com.app.common.connector.ConnectorAuthType;
import com.app.common.connector.ConnectorManifest;
import com.app.common.connector.OAuth2Config;
import com.app.common.entity.ConnectionStatus;
import com.app.common.entity.IntegrationCredential;
import com.app.crypto.util.EncryptionService;
import com.app.persistence.connector.ConnectorRegistry;
import com.app.persistence.repository.IntegrationCredentialRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CredentialAuthResolverTest {
    private static final String CREDENTIAL = "synthetic-credential-id";
    private static final String CONNECTOR = "synthetic-connector-id";
    private static final String ORGANIZATION = "synthetic-org-id";
    private static final String OLD_TOKEN = "synthetic-old-token";
    private static final String REFRESH_TOKEN = "synthetic-refresh-token";
    private static final String NEW_TOKEN = "synthetic-new-token";
    private static final String CLIENT_ID = "synthetic-client-id";
    private static final String CLIENT_SECRET = "synthetic-client-secret";
    private static final String PROVIDER_SECRET = "synthetic-provider-secret";
    private static final String URL = "https://provider.invalid/refresh?marker=" + PROVIDER_SECRET;

    @Mock private IntegrationCredentialRepository credentialRepository;
    @Mock private CredentialLookup credentialLookup;
    @Mock private ConnectorRegistry connectorRegistry;
    @Mock private EncryptionService encryptionService;
    @Mock private RestTemplate restTemplate;
    @Mock private ConnectorOAuthPlatformService platformOAuthService;
    @InjectMocks private CredentialAuthResolver resolver;

    private IntegrationCredential credential;

    @Test
    void applyAuth_credentialOfAnotherOrganizationIsNotFoundAndNoHeaderIsAdded() {
        when(credentialLookup.findUsable("cred-1", "org-b")).thenReturn(Optional.empty());
        HttpHeaders headers = new HttpHeaders();

        assertThrows(IllegalArgumentException.class, () -> resolver.applyAuth("cred-1", "org-b", headers));

        verifyNoInteractions(encryptionService, restTemplate);
        assertNull(headers.getFirst(HttpHeaders.AUTHORIZATION));
    }

    @Test
    void onDemandRefreshUsesNewTokenAndPersistsWithoutLoggingSecrets() {
        prepareProvider();
        when(encryptionService.encryptMap(any())).thenAnswer(inv -> new HashMap<>(inv.<Map<String, String>>getArgument(0)));
        Map<String, Object> tokens = Map.of("access_token", NEW_TOKEN, "expires_in", 3600);
        when(restTemplate.exchange(eq(URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(Map.class)))
                .thenReturn(ResponseEntity.<Map>ok(tokens));

        try (OAuthRefreshLogCapture logs = new OAuthRefreshLogCapture(CredentialAuthResolver.class)) {
            HttpHeaders headers = new HttpHeaders();
            resolver.applyAuth(CREDENTIAL, ORGANIZATION, headers);

            assertThat(headers.getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer " + NEW_TOKEN);
            ArgumentCaptor<IntegrationCredential> captor = ArgumentCaptor.forClass(IntegrationCredential.class);
            verify(credentialRepository).save(captor.capture());
            assertThat(captor.getValue().getCredentials()).containsEntry("access_token", NEW_TOKEN)
                    .containsEntry("refresh_token", REFRESH_TOKEN);
            assertThat(captor.getValue().getTokenExpiresAt()).isAfter(Instant.now().plusSeconds(3500));
            assertThat(captor.getValue().getConnectionStatus()).isEqualTo(ConnectionStatus.ACTIVE);
            assertThat(logs.messages()).contains("On-demand OAuth token refresh succeeded");
            assertPrivate(logs);
        }
    }

    @Test
    void onDemandNetworkFailureKeepsExistingBehaviorWithoutRawException() {
        prepareProvider();
        when(restTemplate.exchange(eq(URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(Map.class)))
                .thenThrow(new ResourceAccessException("URI " + URL,
                        new IOException("nested " + CLIENT_SECRET + "\r\ninjected")));
        verifyFailure("NETWORK_FAILURE");
    }

    @Test
    void onDemandHttpFailureKeepsExistingBehaviorWithoutProviderBody() {
        prepareProvider();
        when(restTemplate.exchange(eq(URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(Map.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.BAD_REQUEST, "provider " + PROVIDER_SECRET,
                        HttpHeaders.EMPTY, ("{\"error\":\"" + REFRESH_TOKEN + "\"}").getBytes(StandardCharsets.UTF_8),
                        StandardCharsets.UTF_8));
        verifyFailure("HTTP 400");
    }

    @Test
    void onDemandMalformedResponseDoesNotExposeNestedTokenMap() {
        prepareProvider();
        Map<String, Object> invalid = Map.of("error_description", Map.of("secret", PROVIDER_SECRET),
                "refresh_token", REFRESH_TOKEN);
        when(restTemplate.exchange(eq(URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(Map.class)))
                .thenReturn(ResponseEntity.<Map>ok(invalid));
        verifyFailure("NO_ACCESS_TOKEN");
    }

    @Test
    void onDemandUnexpectedExceptionDoesNotExposeCause() {
        prepareProvider();
        when(restTemplate.exchange(eq(URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(Map.class)))
                .thenThrow(new IllegalStateException(PROVIDER_SECRET, new IOException(REFRESH_TOKEN)));
        verifyFailure("REFRESH_FAILURE");
    }

    private void verifyFailure(String reason) {
        Map<String, String> before = new HashMap<>(credential.getCredentials());
        Instant expiresAt = credential.getTokenExpiresAt();
        try (OAuthRefreshLogCapture logs = new OAuthRefreshLogCapture(CredentialAuthResolver.class)) {
            HttpHeaders headers = new HttpHeaders();
            resolver.applyAuth(CREDENTIAL, ORGANIZATION, headers);

            // This candidate does not change the existing on-demand failure behavior.
            assertThat(headers.getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer " + OLD_TOKEN);
            assertThat(credential.getCredentials()).isEqualTo(before);
            assertThat(credential.getTokenExpiresAt()).isEqualTo(expiresAt);
            assertThat(credential.getConnectionStatus()).isEqualTo(ConnectionStatus.ACTIVE);
            verifyNoInteractions(credentialRepository);
            verify(encryptionService, never()).encryptMap(any());
            assertThat(logs.messages()).contains("On-demand OAuth token refresh failed: " + reason);
            assertPrivate(logs);
        }
    }

    private void prepareProvider() {
        credential = new IntegrationCredential();
        credential.setId(CREDENTIAL);
        credential.setOrganizationId(ORGANIZATION);
        credential.setConnectorId(CONNECTOR);
        credential.setTokenExpiresAt(Instant.now().plusSeconds(60));
        credential.setTokenType("oauth2");
        credential.setConnectionStatus(ConnectionStatus.ACTIVE);
        credential.setCredentials(new HashMap<>(Map.of(
                "access_token", OLD_TOKEN, "refresh_token", REFRESH_TOKEN,
                "oauth_client_id", CLIENT_ID, "oauth_client_secret", CLIENT_SECRET)));

        ConnectorManifest manifest = new ConnectorManifest();
        manifest.setConnectorId(CONNECTOR);
        manifest.setAuthType(ConnectorAuthType.OAUTH2);
        OAuth2Config oauthConfig = new OAuth2Config();
        oauthConfig.setTokenUrl(URL);
        manifest.setOauth2Config(oauthConfig);

        when(credentialLookup.findUsable(CREDENTIAL, ORGANIZATION)).thenReturn(Optional.of(credential));
        when(encryptionService.decryptMap(any())).thenAnswer(inv -> new HashMap<>(inv.<Map<String, String>>getArgument(0)));
        when(connectorRegistry.findById(CONNECTOR)).thenReturn(Optional.of(manifest));
        when(connectorRegistry.findById(CONNECTOR, ORGANIZATION)).thenReturn(Optional.of(manifest));
        when(platformOAuthService.resolveManagedClient(CONNECTOR)).thenReturn(Optional.empty());
    }

    private static void assertPrivate(OAuthRefreshLogCapture logs) {
        logs.assertPrivate(CREDENTIAL, CONNECTOR, ORGANIZATION, OLD_TOKEN, REFRESH_TOKEN,
                NEW_TOKEN, CLIENT_ID, CLIENT_SECRET, PROVIDER_SECRET, URL, "\r", "\n");
    }
}
