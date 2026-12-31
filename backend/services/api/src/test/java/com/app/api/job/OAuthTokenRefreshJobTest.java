package com.app.api.job;

import com.app.api.oauth.OAuthRefreshLogCapture;
import com.app.api.service.ConnectorOAuthPlatformService;
import com.app.common.connector.ConnectorManifest;
import com.app.common.connector.OAuth2Config;
import com.app.common.entity.ConnectionStatus;
import com.app.common.entity.IntegrationCredential;
import com.app.crypto.util.EncryptionService;
import com.app.persistence.connector.ConnectorRegistry;
import com.app.persistence.repository.IntegrationCredentialRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OAuthTokenRefreshJobTest {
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
    @Mock private ConnectorRegistry connectorRegistry;
    @Mock private RestTemplate restTemplate;
    @Mock private EncryptionService encryptionService;
    @Mock private ConnectorOAuthPlatformService platformOAuthService;
    @InjectMocks private OAuthTokenRefreshJob refreshJob;
    @Captor private ArgumentCaptor<IntegrationCredential> credentialCaptor;
    @Captor private ArgumentCaptor<HttpEntity> requestCaptor;

    private IntegrationCredential credential;
    private ConnectorManifest manifest;

    @BeforeEach
    void setUp() {
        credential = new IntegrationCredential();
        credential.setId(CREDENTIAL);
        credential.setConnectorId(CONNECTOR);
        credential.setOrganizationId(ORGANIZATION);
        credential.setTokenType("oauth2");
        credential.setTokenExpiresAt(Instant.now().plusSeconds(600));
        credential.setConnectionStatus(ConnectionStatus.ACTIVE);
        credential.setCredentials(new HashMap<>(Map.of(
                "access_token", OLD_TOKEN, "refresh_token", REFRESH_TOKEN,
                "oauth_client_id", CLIENT_ID, "oauth_client_secret", CLIENT_SECRET)));
        when(credentialRepository.findByTokenTypeAndTokenExpiresAtBefore(eq("oauth2"), any(Instant.class)))
                .thenReturn(List.of(credential));
        when(encryptionService.decryptMap(any())).thenAnswer(inv -> new HashMap<>(inv.<Map<String, String>>getArgument(0)));

        manifest = new ConnectorManifest();
        manifest.setConnectorId(CONNECTOR);
        OAuth2Config oauthConfig = new OAuth2Config();
        oauthConfig.setTokenUrl(URL);
        manifest.setOauth2Config(oauthConfig);
    }

    // Previously disabled. The complete tenant-aware fixture proves a successful form request,
    // refresh-token preservation and the existing save/expiry semantics.
    @Test
    void refreshExpiringTokens_shouldSuccessfullyRefreshTokens() {
        prepareProvider();
        when(encryptionService.encryptMap(any())).thenAnswer(inv -> new HashMap<>(inv.<Map<String, String>>getArgument(0)));
        Map<String, Object> tokens = Map.of("access_token", NEW_TOKEN, "expires_in", 3600);
        when(restTemplate.exchange(eq(URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(Map.class)))
                .thenReturn(ResponseEntity.<Map>ok(tokens));

        try (OAuthRefreshLogCapture logs = new OAuthRefreshLogCapture(OAuthTokenRefreshJob.class)) {
            refreshJob.refreshExpiringTokens();

            verify(credentialRepository).save(credentialCaptor.capture());
            IntegrationCredential saved = credentialCaptor.getValue();
            assertThat(saved.getCredentials()).containsEntry("access_token", NEW_TOKEN)
                    .containsEntry("refresh_token", REFRESH_TOKEN);
            assertThat(saved.getTokenExpiresAt()).isAfter(Instant.now().plusSeconds(3500));
            assertThat(saved.getConnectionStatus()).isEqualTo(ConnectionStatus.ACTIVE);
            verify(restTemplate).exchange(eq(URL), eq(HttpMethod.POST), requestCaptor.capture(), eq(Map.class));
            assertThat(requestCaptor.getValue().getHeaders().getContentType())
                    .isEqualTo(MediaType.APPLICATION_FORM_URLENCODED);
            assertThat(requestCaptor.getValue().getBody()).isInstanceOf(MultiValueMap.class);
            MultiValueMap<?, ?> form = (MultiValueMap<?, ?>) requestCaptor.getValue().getBody();
            assertThat(form.get("grant_type")).isEqualTo(List.of("refresh_token"));
            assertThat(form.get("refresh_token")).isEqualTo(List.of(REFRESH_TOKEN));
            assertThat(form.get("client_id")).isEqualTo(List.of(CLIENT_ID));
            assertThat(form.get("client_secret")).isEqualTo(List.of(CLIENT_SECRET));
            assertThat(logs.messages()).contains("Scheduled OAuth token refresh succeeded");
            assertPrivate(logs);
        }
    }

    @Test
    void refreshExpiringTokens_shouldSkipIfNoRefreshTokenIsPresent() {
        credential.getCredentials().remove("refresh_token");
        try (OAuthRefreshLogCapture logs = new OAuthRefreshLogCapture(OAuthTokenRefreshJob.class)) {
            refreshJob.refreshExpiringTokens();
            verify(credentialRepository).save(credentialCaptor.capture());
            assertThat(credentialCaptor.getValue().getTokenExpiresAt()).isNull();
            verifyNoInteractions(restTemplate);
            assertThat(logs.messages()).contains("OAuth token refresh skipped: NO_REFRESH_TOKEN");
            assertPrivate(logs);
        }
    }

    // Previously disabled: the stale assertion (no save after failure) contradicted the existing
    // production EXPIRED/save recovery path. Assert that behavior without changing it.
    @Test
    void refreshExpiringTokens_shouldHandleApiErrorsGracefully() {
        prepareProvider();
        when(restTemplate.exchange(eq(URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(Map.class)))
                .thenThrow(new ResourceAccessException("URI " + URL,
                        new IOException("nested " + CLIENT_SECRET + "\r\ninjected")));
        verifyFailure(ConnectionStatus.EXPIRED, "NETWORK_FAILURE");
    }

    @Test
    void fourHundredResponseRevokesCredentialWithoutLoggingBodyOrIdentity() {
        prepareProvider();
        when(restTemplate.exchange(eq(URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(Map.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.UNAUTHORIZED, "provider " + PROVIDER_SECRET,
                        HttpHeaders.EMPTY, ("{\"error\":\"" + REFRESH_TOKEN + "\"}").getBytes(StandardCharsets.UTF_8),
                        StandardCharsets.UTF_8));
        verifyFailure(ConnectionStatus.REVOKED, "HTTP 401");
    }

    @Test
    void fiveHundredResponseExpiresCredentialWithoutLoggingBodyOrIdentity() {
        prepareProvider();
        when(restTemplate.exchange(eq(URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(Map.class)))
                .thenThrow(HttpServerErrorException.create(HttpStatus.SERVICE_UNAVAILABLE, "provider " + PROVIDER_SECRET,
                        HttpHeaders.EMPTY, ("{\"error\":\"" + REFRESH_TOKEN + "\"}").getBytes(StandardCharsets.UTF_8),
                        StandardCharsets.UTF_8));
        verifyFailure(ConnectionStatus.EXPIRED, "HTTP 503");
    }

    @Test
    void invalidTokenResponseMapExpiresCredentialWithoutLoggingNestedValues() {
        prepareProvider();
        Map<String, Object> invalid = Map.of("error_description", Map.of("client_secret", CLIENT_SECRET,
                "provider", PROVIDER_SECRET), "refresh_token", REFRESH_TOKEN);
        when(restTemplate.exchange(eq(URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(Map.class)))
                .thenReturn(ResponseEntity.<Map>ok(invalid));
        verifyFailure(ConnectionStatus.EXPIRED, "NO_ACCESS_TOKEN");
    }

    @Test
    void unexpectedExceptionExpiresCredentialWithoutLoggingCause() {
        prepareProvider();
        when(restTemplate.exchange(eq(URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(Map.class)))
                .thenThrow(new IllegalStateException(PROVIDER_SECRET, new IOException(REFRESH_TOKEN)));
        verifyFailure(ConnectionStatus.EXPIRED, "REFRESH_FAILURE");
    }

    private void verifyFailure(ConnectionStatus expected, String reason) {
        Map<String, String> before = new HashMap<>(credential.getCredentials());
        Instant oldExpiresAt = credential.getTokenExpiresAt();
        try (OAuthRefreshLogCapture logs = new OAuthRefreshLogCapture(OAuthTokenRefreshJob.class)) {
            refreshJob.refreshExpiringTokens();
            verify(credentialRepository).save(credentialCaptor.capture());
            IntegrationCredential saved = credentialCaptor.getValue();
            assertThat(saved.getConnectionStatus()).isEqualTo(expected);
            assertThat(saved.getCredentials()).isEqualTo(before);
            assertThat(saved.getTokenExpiresAt()).isEqualTo(oldExpiresAt);
            verify(encryptionService, never()).encryptMap(any());
            assertThat(logs.messages()).contains("Scheduled OAuth token refresh failed: " + reason);
            assertPrivate(logs);
        }
    }

    private void prepareProvider() {
        when(connectorRegistry.findById(CONNECTOR, ORGANIZATION)).thenReturn(Optional.of(manifest));
        when(platformOAuthService.resolveManagedClient(CONNECTOR)).thenReturn(Optional.empty());
    }

    private static void assertPrivate(OAuthRefreshLogCapture logs) {
        logs.assertPrivate(CREDENTIAL, CONNECTOR, ORGANIZATION, OLD_TOKEN, REFRESH_TOKEN,
                NEW_TOKEN, CLIENT_ID, CLIENT_SECRET, PROVIDER_SECRET, URL, "\r", "\n");
    }
}
