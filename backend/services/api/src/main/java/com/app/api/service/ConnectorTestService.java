package com.app.api.service;

import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.api.dto.ConnectorTestRequest;
import com.app.api.service.auth.CredentialLookup;
import com.app.api.service.organization.OrganizationAccess;
import com.app.api.dto.ConnectorTestResult;
import com.app.common.connector.ConnectorAction;
import com.app.common.connector.ConnectorAuthType;
import com.app.common.connector.ConnectorManifest;
import com.app.common.entity.IntegrationCredential;
import com.app.common.exception.ResourceNotFoundException;
import com.app.crypto.util.EncryptionService;
import com.app.common.net.OutboundUrlGuard;
import com.app.persistence.connector.ConnectorRegistry;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;

import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Executes a one-shot test call for a connector action using real credentials.
 *
 * <p>This service is intentionally <b>separate</b> from {@code ConnectorTaskExecutor}
 * because test calls have different semantics:
 * <ul>
 *   <li>No {@code ExecutionContext} — inputs are provided directly.</li>
 *   <li>No retry logic — test calls should fail immediately and show the raw error.</li>
 *   <li>Returns a rich {@link ConnectorTestResult} with duration metrics.</li>
 * </ul>
 *
 * <p><b>Warning:</b> This makes a real HTTP call to the downstream API using real
 * credentials. Actions that mutate state (e.g. "Post Message") will execute for real.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConnectorTestService {

    private final ConnectorRegistry connectorRegistry;
    private final OrganizationAccess organizationAccess;
    private final CredentialLookup credentialLookup;
    private final EncryptionService encryptionService;
    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final WorkflowSecurityProperties securityProperties;

    public ConnectorTestResult testAction(String connectorId, ConnectorTestRequest request) {
        String organizationId = organizationAccess.requireOrganizationId();
        ConnectorManifest manifest = connectorRegistry.findById(connectorId, organizationId)
                .orElseThrow(() -> new ResourceNotFoundException("ConnectorManifest", connectorId));

        ConnectorAction action = manifest.getActions().stream()
                .filter(a -> a.getActionId().equals(request.getActionId()))
                .findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("ConnectorAction", request.getActionId()));

        String path = action.getPath();
        Map<String, Object> inputs = request.getInputs() != null ? request.getInputs() : new HashMap<>();

        // Substitute path parameters
        if (action.getPathParams() != null) {
            for (String param : action.getPathParams()) {
                Object val = inputs.remove(param);
                if (val != null) {
                    path = path.replace("{" + param + "}", val.toString());
                }
            }
        }

        String url = baseUrlFor(connectorId, manifest) + path;
        OutboundUrlGuard.requireAllowed(url, securityProperties.isAllowPrivateOutbound());
        HttpHeaders headers = new HttpHeaders();

        if (action.getFixedHeaders() != null) {
            action.getFixedHeaders().forEach(headers::add);
        }
        applyAuth(manifest, request.getCredentialId(), organizationId, headers);

        Map<String, Object> body = buildBody(action, inputs);
        HttpEntity<Object> requestEntity = new HttpEntity<>(body, headers);

        log.info("Connector test call: connectorId={}, actionId={}, url={}", connectorId, request.getActionId(), url);

        long start = System.currentTimeMillis();
        try {
            ResponseEntity<String> response = restTemplate.exchange(
                    url,
                    HttpMethod.valueOf(Objects.requireNonNull(action.getMethod().toUpperCase())),
                    requestEntity,
                    String.class);

            long durationMs = System.currentTimeMillis() - start;
            Object parsed = parseBody(response.getBody());

            return ConnectorTestResult.builder()
                    .success(response.getStatusCode().is2xxSuccessful())
                    .statusCode(response.getStatusCode().value())
                    .durationMs(durationMs)
                    .response(parsed)
                    .build();

        } catch (HttpStatusCodeException e) {
            long durationMs = System.currentTimeMillis() - start;
            Object errorBody = parseBody(e.getResponseBodyAsString());
            return ConnectorTestResult.builder()
                    .success(false)
                    .statusCode(e.getStatusCode().value())
                    .durationMs(durationMs)
                    .response(errorBody)
                    .error("HTTP " + e.getStatusCode().value() + ": " + e.getStatusCode())
                    .build();

        } catch (Exception e) {
            long durationMs = System.currentTimeMillis() - start;
            return ConnectorTestResult.builder()
                    .success(false)
                    .statusCode(0)
                    .durationMs(durationMs)
                    .error("Network error: " + e.getMessage())
                    .build();
        }
    }

    // ─── Auth ──────────────────────────────────────────────────────────────────

    /**
     * Credentials are sent only to the base URL of the platform connector with the same id. An organization
     * may override a connector's actions, but not the host that receives its tokens.
     */
    private String baseUrlFor(String connectorId, ConnectorManifest manifest) {
        if (manifest.getAuthType() == ConnectorAuthType.NONE) {
            return manifest.getBaseUrl();
        }
        return connectorRegistry.findById(connectorId)
                .map(ConnectorManifest::getBaseUrl)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Credentials can only be used with a platform connector."));
    }

    private void applyAuth(ConnectorManifest manifest, String credentialId, String organizationId, HttpHeaders headers) {
        if (manifest.getAuthType() == ConnectorAuthType.NONE) return;
        if (credentialId == null || credentialId.isBlank()) {
            throw new IllegalArgumentException("A credential is required to test this connector.");
        }

        // Another organization's credential id resolves as not found.
        IntegrationCredential credential = credentialLookup.findUsable(credentialId, organizationId)
                .orElseThrow(() -> new IllegalArgumentException("Credential not found: " + credentialId));

        Map<String, String> creds = credential.getCredentials();
        if (creds == null) return;
        creds = encryptionService.decryptMap(creds);

        switch (manifest.getAuthType()) {
            case BEARER_TOKEN -> {
                String token = creds.get("token");
                if (token != null) {
                    String prefix = manifest.getAuthHeaderPrefix() != null ? manifest.getAuthHeaderPrefix() : "Bearer ";
                    headers.add(HttpHeaders.AUTHORIZATION, prefix + token);
                }
            }
            case API_KEY -> {
                String headerName = manifest.getAuthHeaderName();
                if (headerName != null && creds.get("apiKey") != null) {
                    headers.add(headerName, creds.get("apiKey"));
                }
            }
            case BASIC_AUTH -> {
                String username = creds.get("username");
                String password = creds.get("password");
                if (username != null && password != null) {
                    String encoded = Base64.getEncoder().encodeToString((username + ":" + password).getBytes());
                    headers.add(HttpHeaders.AUTHORIZATION, "Basic " + encoded);
                }
            }
            case OAUTH2, CUSTOM_HEADER -> {
                if (manifest.getAuthType() == ConnectorAuthType.OAUTH2 && creds.containsKey("access_token")) {
                    headers.add(HttpHeaders.AUTHORIZATION, "Bearer " + creds.get("access_token"));
                } else {
                    creds.forEach(headers::add);
                }
            }
        }
    }

    // ─── Body ──────────────────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private Map<String, Object> buildBody(ConnectorAction action, Map<String, Object> inputs) {
        if ("GET".equalsIgnoreCase(action.getMethod())) return null;
        
        // Test calls bypass input scripts because the user is expected
        // to provide pre-evaluated test inputs in the UI dialogue.
        if (action.getInputScript() != null && !action.getInputScript().isBlank()) {
            log.info("Bypassing input script evaluation for test call (action={})", action.getActionId());
        }
        
        // Default behavior if no script
        Map<String, Object> body = new LinkedHashMap<>();
        if (action.getFixedBody() != null) body.putAll(action.getFixedBody());
        if (inputs != null) body.putAll(inputs);
        return body.isEmpty() ? null : body;
    }

    private Object parseBody(String body) {
        if (body == null || body.isBlank()) return null;
        try {
            if (body.trim().startsWith("{") || body.trim().startsWith("[")) {
                return objectMapper.readValue(body, new TypeReference<Object>() {});
            }
        } catch (Exception ignored) {}
        return body;
    }
}
