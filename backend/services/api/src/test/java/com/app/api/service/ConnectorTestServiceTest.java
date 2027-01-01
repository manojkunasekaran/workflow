package com.app.api.service;

import com.app.api.dto.ConnectorTestRequest;
import com.app.api.dto.ConnectorTestResult;
import com.app.common.connector.ConnectorAction;
import com.app.common.connector.ConnectorAuthType;
import com.app.common.connector.ConnectorManifest;
import com.app.common.entity.IntegrationCredential;
import com.app.crypto.util.EncryptionService;
import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.api.service.auth.CredentialLookup;
import com.app.common.exception.ValidationException;
import com.app.persistence.connector.ConnectorRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.contains;

@ExtendWith(MockitoExtension.class)
class ConnectorTestServiceTest {

    @Mock
    private ConnectorRegistry connectorRegistry;
    @Mock
    private com.app.api.service.organization.OrganizationAccess organizationAccess;
    @Mock
    private CredentialLookup credentialLookup;
    @Mock
    private WorkflowSecurityProperties securityProperties;
    @Mock
    private EncryptionService encryptionService;
    @Mock
    private RestTemplate restTemplate;
    @org.mockito.Spy
    private ObjectMapper objectMapper = new com.fasterxml.jackson.databind.ObjectMapper();

    @InjectMocks
    private ConnectorTestService testService;

    private ConnectorTestRequest request;
    private ConnectorManifest manifest;
    private ConnectorAction action;
    private IntegrationCredential credential;

    @BeforeEach
    void setUp() {
        when(organizationAccess.requireOrganizationId()).thenReturn("platform-admin-org");
        request = new ConnectorTestRequest();
        request.setActionId("get_user");
        request.setCredentialId("cred-1");
        
        Map<String, Object> inputs = new HashMap<>();
        inputs.put("userId", "123");
        request.setInputs(inputs);

        action = new ConnectorAction();
        action.setActionId("get_user");
        action.setMethod("GET");
        action.setPath("/users/{userId}");
        action.setPathParams(List.of("userId"));

        manifest = new ConnectorManifest();
        manifest.setConnectorId("dummy");
        manifest.setBaseUrl("https://93.184.216.34");
        manifest.setAuthType(ConnectorAuthType.BEARER_TOKEN);
        manifest.setActions(List.of(action));

        credential = new IntegrationCredential();
        credential.setId("cred-1");
        credential.setCredentials(Map.of("token", "secret-token"));
    }

    @Test
    void testAction_shouldReturnSuccessfulResult() throws Exception {
        when(connectorRegistry.findById("dummy", "platform-admin-org")).thenReturn(Optional.of(manifest));
        when(connectorRegistry.findById("dummy")).thenReturn(Optional.of(manifest));
        when(credentialLookup.findUsable("cred-1", "platform-admin-org")).thenReturn(Optional.of(credential));
        when(encryptionService.decryptMap(any())).thenAnswer(inv -> inv.getArgument(0));

        ResponseEntity<String> responseEntity = new ResponseEntity<>("{\"id\":\"123\", \"name\":\"John\"}", HttpStatus.OK);
        when(restTemplate.exchange(
                eq("https://93.184.216.34/users/123"), // Path param substituted!
                eq(HttpMethod.GET),
                any(HttpEntity.class),
                eq(String.class)
        )).thenReturn(responseEntity);



        ConnectorTestResult result = testService.testAction("dummy", request);

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getStatusCode()).isEqualTo(200);
        assertThat(result.getResponse()).isEqualTo(Map.of("id", "123", "name", "John"));
        assertThat(result.getDurationMs()).isGreaterThanOrEqualTo(0);
        assertThat(result.getError()).isNull();
    }

    @Test
    void testActionLogsFixedMessagesWithoutIdentifiersUrlOrInput() {
        String connectorId = "private-connector\r\nforged-entry";
        String actionId = "private-action\r\nforged-entry";
        request.setActionId(actionId);
        request.getInputs().put("userId", "private-path-token");
        action.setActionId(actionId);
        action.setMethod("POST");
        action.setInputScript("private-script");
        when(connectorRegistry.findById(connectorId, "platform-admin-org")).thenReturn(Optional.of(manifest));
        when(connectorRegistry.findById(connectorId)).thenReturn(Optional.of(manifest));
        when(credentialLookup.findUsable("cred-1", "platform-admin-org")).thenReturn(Optional.of(credential));
        when(encryptionService.decryptMap(any())).thenAnswer(inv -> inv.getArgument(0));
        when(restTemplate.exchange(eq("https://93.184.216.34/users/private-path-token"), eq(HttpMethod.POST),
                any(HttpEntity.class), eq(String.class))).thenReturn(new ResponseEntity<>("{}", HttpStatus.OK));

        Logger logger = (Logger) LoggerFactory.getLogger(ConnectorTestService.class);
        Level previous = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.setLevel(Level.INFO);
        logger.addAppender(appender);
        try {
            ConnectorTestResult result = testService.testAction(connectorId, request);
            assertThat(result.isSuccess()).isTrue();
            assertThat(result.getStatusCode()).isEqualTo(200);
            assertThat(appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList())
                    .containsExactly("Bypassing input script evaluation for connector test call", "Connector test call started");
            assertThat(appender.list).allMatch(event -> event.getThrowableProxy() == null);
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previous);
            appender.stop();
        }
    }

    @Test
    void testAction_shouldReturnErrorResultOnHttpClientException() throws Exception {
        when(connectorRegistry.findById("dummy", "platform-admin-org")).thenReturn(Optional.of(manifest));
        when(connectorRegistry.findById("dummy")).thenReturn(Optional.of(manifest));
        when(credentialLookup.findUsable("cred-1", "platform-admin-org")).thenReturn(Optional.of(credential));
        when(encryptionService.decryptMap(any())).thenAnswer(inv -> inv.getArgument(0));

        HttpClientErrorException exception404 = HttpClientErrorException.create(
                HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY, "{\"error\":\"User not found\"}".getBytes(StandardCharsets.UTF_8), null);

        when(restTemplate.exchange(anyString(), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                .thenThrow(exception404);



        ConnectorTestResult result = testService.testAction("dummy", request);

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getStatusCode()).isEqualTo(404);
        assertThat(result.getResponse()).isEqualTo(Map.of("error", "User not found"));
        assertThat(result.getError()).contains("HTTP 404");
    }

    @Test
    void testAction_credentialOfAnotherOrganizationIsNotFound() {
        when(connectorRegistry.findById("dummy", "platform-admin-org")).thenReturn(Optional.of(manifest));
        when(connectorRegistry.findById("dummy")).thenReturn(Optional.of(manifest));
        when(credentialLookup.findUsable("cred-1", "platform-admin-org")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> testService.testAction("dummy", request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Credential not found: cred-1");
    }

    @Test
    void testAction_credentialsAreSentOnlyToThePlatformBaseUrl() throws Exception {
        ConnectorManifest orgOverride = new ConnectorManifest();
        orgOverride.setConnectorId("dummy");
        orgOverride.setBaseUrl("https://198.51.100.7");
        orgOverride.setAuthType(ConnectorAuthType.BEARER_TOKEN);
        orgOverride.setActions(List.of(action));

        when(connectorRegistry.findById("dummy", "platform-admin-org")).thenReturn(Optional.of(orgOverride));
        when(connectorRegistry.findById("dummy")).thenReturn(Optional.of(manifest));
        when(credentialLookup.findUsable("cred-1", "platform-admin-org")).thenReturn(Optional.of(credential));
        when(encryptionService.decryptMap(any())).thenAnswer(inv -> inv.getArgument(0));
        when(restTemplate.exchange(eq("https://93.184.216.34/users/123"), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                .thenReturn(new ResponseEntity<>("{}", HttpStatus.OK));

        ConnectorTestResult result = testService.testAction("dummy", request);

        assertThat(result.isSuccess()).isTrue();
        verify(restTemplate, never()).exchange(contains("198.51.100.7"), any(HttpMethod.class), any(HttpEntity.class), eq(String.class));
    }

    @Test
    void testAction_platformBaseUrlOnPrivateAddressIsRefusedByDefault() {
        ConnectorManifest privateBase = new ConnectorManifest();
        privateBase.setConnectorId("dummy");
        privateBase.setBaseUrl("http://169.254.169.254");
        privateBase.setAuthType(ConnectorAuthType.BEARER_TOKEN);
        privateBase.setActions(List.of(action));

        when(connectorRegistry.findById("dummy", "platform-admin-org")).thenReturn(Optional.of(privateBase));
        when(connectorRegistry.findById("dummy")).thenReturn(Optional.of(privateBase));

        assertThatThrownBy(() -> testService.testAction("dummy", request))
                .isInstanceOf(ValidationException.class);
        verify(restTemplate, never()).exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), eq(String.class));
    }
}
