package com.app.api.controller;

import com.app.api.config.properties.WorkflowSecurityProperties;
import com.app.api.context.AuthContext;
import com.app.api.context.OrganizationContext;
import com.app.api.service.auth.AuthSessionService;
import com.app.api.service.auth.UserAuthService;
import com.app.api.service.auth.OrganizationMembershipService;
import com.app.api.service.organization.OrganizationAccess;
import com.app.api.dto.OAuthAuthorizeRequest;
import com.app.api.dto.OAuthAuthorizeResponse;
import com.app.api.oauth.OAuthClientCredentials;
import com.app.api.oauth.OAuthHttpForm;
import com.app.api.oauth.Pkce;
import com.app.api.service.ConnectorOAuthPlatformService;
import com.app.api.service.IntegrationCredentialService;
import com.app.common.connector.ConnectorManifest;
import com.app.common.connector.ConnectorScope;
import com.app.common.entity.AuthSession;
import com.app.common.entity.UserAccount;
import com.app.common.exception.AccessDeniedException;
import com.app.common.exception.UnauthorizedException;
import com.app.common.entity.IntegrationCredential;
import com.app.common.entity.OAuthState;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.exception.ValidationException;
import com.app.common.net.OutboundUrlGuard;
import com.app.crypto.util.EncryptionService;
import com.app.persistence.connector.ConnectorRegistry;
import com.app.persistence.repository.OAuthStateRepository;
import com.app.persistence.repository.OrganizationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.servlet.view.RedirectView;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Connector OAuth2 authorization-code flow with PKCE (RFC 7636) and state bound to the initiating user.
 *
 * <p>Two client modes exist and they never share URLs with each other:
 * <ul>
 *   <li><b>Managed</b> (platform client id and secret): the authorize and token URLs come only from the SYSTEM
 *       connector definition. An organization cannot redirect the platform secret to its own host.</li>
 *   <li><b>Custom</b> (organization client id and secret): the organization's definition may be used, and its
 *       URLs must still be https and pass {@link OutboundUrlGuard}.</li>
 * </ul>
 * The organization is always the caller's active organization from the session. A client-supplied
 * organization id is not read.
 */
@Slf4j
@RestController
@RequestMapping("/oauth")
@RequiredArgsConstructor
public class ConnectorOAuthController {

    private final ConnectorRegistry connectorRegistry;
    private final OrganizationRepository organizationRepository;
    private final Environment environment;
    private final ConnectorOAuthPlatformService platformOAuthService;
    private final IntegrationCredentialService credentialService;
    private final OAuthStateRepository stateRepository;
    private final RestTemplate restTemplate;
    private final EncryptionService encryptionService;
    private final OrganizationAccess organizationAccess;
    private final AuthSessionService authSessionService;
    private final UserAuthService userAuthService;
    private final OrganizationMembershipService membershipService;
    private final WorkflowSecurityProperties securityProperties;

    /** Managed client only. Secrets never travel in the query string; bring-your-own clients use the POST variant. */
    @GetMapping("/{connectorId}/authorize")
    public RedirectView authorizeGet(@PathVariable String connectorId) {
        return new RedirectView(beginAuthorization(connectorId, null, null, null, null));
    }

    @PostMapping("/{connectorId}/authorize")
    public OAuthAuthorizeResponse authorizePost(
            @PathVariable String connectorId,
            @RequestBody OAuthAuthorizeRequest request) {
        String authUrl = beginAuthorization(
                connectorId,
                request.getClientId(),
                request.getClientSecret(),
                request.getScopes(),
                request.getAllowedDomains());
        return new OAuthAuthorizeResponse(authUrl);
    }

    @GetMapping("/callback")
    public RedirectView callback(
            @RequestParam String code, @RequestParam String state, HttpServletRequest request) {
        OAuthState oauthState = stateRepository.findById(state).orElse(null);

        if (oauthState == null || oauthState.getExpiresAt() == null
                || !oauthState.getExpiresAt().isAfter(Instant.now())) {
            log.warn("OAuth2 callback received with invalid or expired state");
            return buildErrorRedirect("State token is invalid or expired. Please try connecting again.");
        }

        // Login CSRF defence: the browser completing the callback must hold a session of the user who started it.
        // The callback path is excluded from SessionOrganizationContextFilter, so the session is resolved here.
        if (verifiedInitiatingSession(oauthState, request) == null) {
            log.warn("OAuth2 callback rejected: initiating session or tenant not authorized");
            return buildErrorRedirect("Connection could not be verified. Please start the connection again from this browser.");
        }

        // Consume exactly one still-unexpired, bound state after current authority checks.
        // A rejected callback must not destroy another actor's pending state.
        long consumed = stateRepository.deleteByIdAndInitiatingUserIdAndOrganizationIdAndConnectorIdAndExpiresAtAfter(
                state, oauthState.getInitiatingUserId(), oauthState.getOrganizationId(),
                oauthState.getConnectorId(), Instant.now());
        if (consumed != 1L) {
            log.warn("OAuth2 callback rejected: state unavailable");
            return buildErrorRedirect("State token is invalid or expired. Please try connecting again.");
        }

        String orgId = oauthState.getOrganizationId();
        ConnectorManifest manifest = resolveDefinition(
                oauthState.getConnectorId(), orgId, hasText(oauthState.getCustomClientId()));

        OAuthClientCredentials.Resolved managed = resolveManagedOrCustomClient(oauthState);
        String clientId = managed.clientId();
        String clientSecret = managed.clientSecret();
        if (clientId == null || clientId.isBlank()) {
            return buildErrorRedirect(
                    "Managed OAuth is not configured for this app. Ask a platform admin to set Client ID and Secret under Apps, or use Custom OAuth2.");
        }

        try {
            // Validated here, before any secret is sent: the token URL must be https and not an internal address.
            URI tokenUri = requireHttpsEndpoint(manifest.getOauth2Config().getTokenUrl());

            Map<String, String> tokenRequestBody = new HashMap<>();
            tokenRequestBody.put("client_id", clientId);
            if (clientSecret != null && !clientSecret.isBlank()) {
                tokenRequestBody.put("client_secret", clientSecret);
            }
            tokenRequestBody.put("code", code);
            tokenRequestBody.put("grant_type", "authorization_code");
            tokenRequestBody.put("redirect_uri", getCallbackUrl());
            if (oauthState.getEncryptedPkceVerifier() != null) {
                tokenRequestBody.put("code_verifier", encryptionService.decrypt(oauthState.getEncryptedPkceVerifier()));
            }

            @SuppressWarnings("unchecked")
            ResponseEntity<Map> response = restTemplate.exchange(
                    tokenUri,
                    HttpMethod.POST,
                    OAuthHttpForm.postEntity(tokenRequestBody),
                    Map.class);

            @SuppressWarnings("unchecked")
            Map<String, Object> tokenResponse = response.getBody();

            if (tokenResponse == null || !tokenResponse.containsKey("access_token")) {
                log.error("OAuth2 token exchange failed: invalid provider response");
                return buildErrorRedirect("Token exchange failed: provider returned an invalid response.");
            }

            // Provider exchange may take time. Re-read current session/grant/membership
            // before any credential write. Do not trust a stale pre-exchange principal.
            AuthSession current = verifiedInitiatingSession(oauthState, request);
            if (current == null) {
                return buildErrorRedirect("Connection could not be verified. Please start the connection again from this browser.");
            }

            String savedCredentialId;
            AuthContext.set(current.getUserId(), current.getId(), false);
            OrganizationContext.setOrganizationId(orgId);
            try {
                savedCredentialId = saveCredential(manifest, oauthState, tokenResponse);
            } finally {
                OrganizationContext.clear();
                AuthContext.clear();
            }

            log.info("OAuth2 credential saved successfully");

            String connectorLabel = URLEncoder.encode(manifest.getDisplayName(), StandardCharsets.UTF_8);
            return new RedirectView(getFrontendUrl() + "/oauth-callback?status=success&credentialId=" + savedCredentialId
                    + "&connector=" + connectorLabel);

        } catch (Exception e) {
            // Provider/client exceptions can contain credentials, codes, response bodies or URLs.
            log.error("OAuth2 token exchange failed");
            return buildErrorRedirect("Token exchange failed. Please start the connection again.");
        }
    }

    /**
     * The filter-exempt callback independently checks the same current account mode and
     * tenant access as a normal authenticated request, in addition to the state actor.
     */
    private AuthSession verifiedInitiatingSession(OAuthState oauthState, HttpServletRequest request) {
        String initiatingUserId = oauthState.getInitiatingUserId();
        String organizationId = oauthState.getOrganizationId();
        if (!hasText(initiatingUserId) || !hasText(organizationId)) {
            return null;
        }
        AuthSession session = authSessionService.readSessionTokenFromCookie(request)
                .flatMap(authSessionService::findValidSession)
                .orElse(null);
        if (session == null || session.getUserId() == null
                || !initiatingUserId.equals(session.getUserId().toHexString())
                || !organizationId.equals(session.getActiveOrganizationId())) {
            return null;
        }
        try {
            // requireUser enforces the current configured account sign-in mode.
            UserAccount account = userAuthService.requireUser(session);
            if (!session.getUserId().equals(account.getId())) {
                return null;
            }
            membershipService.assertCanAccessOrganization(account.getId(), organizationId, false);
            return organizationRepository.existsById(organizationId) ? session : null;
        } catch (UnauthorizedException | AccessDeniedException denied) {
            return null;
        }
    }

    private String beginAuthorization(
            String connectorId,
            String clientId,
            String clientSecret,
            String scopes,
            String allowedDomains) {
        String orgId = organizationAccess.requireOrganizationId();
        if (!organizationRepository.existsById(orgId)) {
            throw new ValidationException("Organization not found.");
        }

        boolean customClient = hasText(clientId);
        ConnectorManifest manifest = resolveDefinition(connectorId, orgId, customClient);
        if (manifest.getOauth2Config() == null) {
            throw new IllegalArgumentException("Connector '" + connectorId + "' does not support OAuth2");
        }
        URI authorizationUri = requireHttpsEndpoint(manifest.getOauth2Config().getAuthorizationUrl());

        String finalClientId = customClient
                ? clientId.trim()
                : platformOAuthService
                        .resolveManagedClient(connectorId)
                        .map(OAuthClientCredentials.Resolved::clientId)
                        .orElse(null);
        if (finalClientId == null) {
            throw new IllegalStateException(
                    "Managed OAuth is not configured for connector: " + connectorId
                            + ". Platform admin must set OAuth credentials under Apps → " + connectorId
                            + ", or use Custom OAuth2.");
        }

        String pkceVerifier = Pkce.newVerifier();

        OAuthState state = new OAuthState();
        state.setId(UUID.randomUUID().toString());
        state.setConnectorId(connectorId);
        state.setOrganizationId(orgId);
        state.setInitiatingUserId(AuthContext.requireUserId().toHexString());
        state.setExpiresAt(Instant.now().plusSeconds(600));
        state.setEncryptedPkceVerifier(encryptionService.encrypt(pkceVerifier));
        if (customClient) {
            state.setCustomClientId(finalClientId);
            if (clientSecret != null && !clientSecret.isBlank()) {
                state.setCustomClientSecret(encryptionService.encrypt(clientSecret));
            }
            state.setCustomScopes(scopes);
            state.setAllowedDomains(allowedDomains);
        }
        stateRepository.save(state);

        String scopeValue = scopes != null && !scopes.isEmpty()
                ? scopes
                : String.join(
                        " ",
                        manifest.getOauth2Config().getDefaultScopes() != null
                                ? manifest.getOauth2Config().getDefaultScopes()
                                : Collections.emptyList());

        String authUrl = UriComponentsBuilder
                .fromUri(authorizationUri)
                .queryParam("client_id", finalClientId)
                .queryParam("redirect_uri", getCallbackUrl())
                .queryParam("response_type", "code")
                .queryParam("state", state.getId())
                .queryParam("scope", scopeValue)
                .queryParam("code_challenge", Pkce.challengeS256(pkceVerifier))
                .queryParam("code_challenge_method", Pkce.CHALLENGE_METHOD)
                .build(false)
                .toUriString();

        // Authorization state is a one-time secret, never a diagnostic identifier.
        log.info("Initiating OAuth2 flow");
        return authUrl;
    }

    /**
     * Managed clients use only the SYSTEM definition. Custom clients use the organization's override when one
     * exists, otherwise the SYSTEM definition.
     */
    private ConnectorManifest resolveDefinition(String connectorId, String orgId, boolean customClient) {
        if (customClient) {
            return connectorRegistry
                    .findById(connectorId, orgId)
                    .orElseThrow(() -> new ResourceNotFoundException("ConnectorManifest", connectorId));
        }
        return connectorRegistry
                .findById(connectorId, null)
                .filter(manifest -> manifest.getScope() == ConnectorScope.SYSTEM)
                .orElseThrow(() -> new ResourceNotFoundException("ConnectorManifest", connectorId));
    }

    /**
     * OAuth endpoints are called with client secrets or redirect the browser to them, so they must be https and
     * must pass the outbound guard (no loopback, link-local, private or metadata targets unless explicitly allowed).
     */
    private URI requireHttpsEndpoint(String url) {
        if (url == null || url.isBlank()) {
            throw new ValidationException("OAuth endpoint is not configured for this connector.");
        }
        URI uri = OutboundUrlGuard.requireAllowed(url, securityProperties.isAllowPrivateOutbound());
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            throw new ValidationException("OAuth endpoints must use https.");
        }
        return uri;
    }

    private String saveCredential(
            ConnectorManifest manifest, OAuthState oauthState, Map<String, Object> tokenData) {
        IntegrationCredential credential = new IntegrationCredential();
        credential.setOrganizationId(oauthState.getOrganizationId());
        credential.setConnectorId(manifest.getConnectorId());
        // Bind the owner to the same actor independently re-verified by the callback.
        credential.setCredentialScope(com.app.common.entity.CredentialScope.PERSONAL);
        credential.setUserId(oauthState.getInitiatingUserId());
        credential.setName(manifest.getDisplayName() + " OAuth2");
        credential.setType("OAUTH2");
        credential.setTokenType("oauth2");

        credential.setConnectionStatus(com.app.common.entity.ConnectionStatus.ACTIVE);
        credential.setConnectedAs("OAuth Account");

        Object expiresIn = tokenData.get("expires_in");
        if (expiresIn instanceof Number) {
            long seconds = ((Number) expiresIn).longValue();
            credential.setTokenExpiresAt(Instant.now().plusSeconds(seconds));
        }

        Map<String, String> creds = new HashMap<>();
        tokenData.forEach((k, v) -> creds.put(k, String.valueOf(v)));
        if (oauthState.getAllowedDomains() != null && !oauthState.getAllowedDomains().isEmpty()) {
            creds.put("allowed_domains", oauthState.getAllowedDomains());
        }
        if (oauthState.getCustomClientId() != null && !oauthState.getCustomClientId().isBlank()) {
            creds.put(OAuthClientCredentials.CLIENT_ID_KEY, oauthState.getCustomClientId());
            String secret = resolveStateClientSecret(oauthState);
            if (secret != null && !secret.isBlank()) {
                creds.put(OAuthClientCredentials.CLIENT_SECRET_KEY, secret);
            }
        }

        credential.setCredentials(creds);
        IntegrationCredential saved = credentialService.createOAuthCredential(credential);
        return saved.getId();
    }

    private String resolveStateClientSecret(OAuthState oauthState) {
        if (oauthState.getCustomClientSecret() != null && !oauthState.getCustomClientSecret().isBlank()) {
            return encryptionService.decrypt(oauthState.getCustomClientSecret());
        }
        return null;
    }

    private OAuthClientCredentials.Resolved resolveManagedOrCustomClient(OAuthState oauthState) {
        if (hasText(oauthState.getCustomClientId())) {
            String secret = resolveStateClientSecret(oauthState);
            return new OAuthClientCredentials.Resolved(oauthState.getCustomClientId(), secret);
        }
        return platformOAuthService
                .resolveManagedClient(oauthState.getConnectorId())
                .orElse(new OAuthClientCredentials.Resolved(null, null));
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private RedirectView buildErrorRedirect(String message) {
        return new RedirectView(getFrontendUrl() + "/oauth-callback?status=error&message="
                + URLEncoder.encode(message, StandardCharsets.UTF_8));
    }

    private String getCallbackUrl() {
        return environment.getProperty("workflow.api.base-url", "http://localhost:8080") + "/rest/oauth/callback";
    }

    private String getFrontendUrl() {
        return environment.getProperty("workflow.frontend.base-url", "http://localhost:5173");
    }
}
