package com.app.core.executors.llm;

import com.app.common.entity.CredentialScope;
import com.app.common.entity.IntegrationCredential;
import com.app.common.entity.LlmProviderType;

import java.net.URI;
import java.util.Map;

/**
 * Bind an explicitly selected tenant credential to its provider's HTTPS origin.
 * Do not infer trust from a workflow-supplied URL or an unbound generic token.
 */
public record LlmCredentialBinding(LlmProviderType providerType, URI endpoint,
                                   String apiKey, Map<String, String> extraHeaders) {
    public static LlmCredentialBinding resolve(IntegrationCredential credential, String organizationId,
                                               String actorId, String override, String model, boolean stream) {
        if (credential == null || organizationId == null || organizationId.isBlank()
                || !organizationId.equals(credential.getOrganizationId())
                || !(credential.getCredentialScope() == CredentialScope.ORG_SHARED
                    || (credential.getCredentialScope() == CredentialScope.PERSONAL
                        && actorId != null && !actorId.isBlank() && actorId.equals(credential.getUserId())))) {
            throw denied();
        }

        Map<String, String> secrets = credential.getCredentials();
        if (secrets == null) throw denied();
        String key = secrets.get("token");
        if (key == null || key.isBlank()) key = secrets.get("apiKey");
        if (key == null || key.isBlank()) key = secrets.get("api_key");
        if (key == null || key.isBlank() || key.indexOf('\r') >= 0 || key.indexOf('\n') >= 0) throw denied();

        String connector = credential.getConnectorId();
        if (connector == null) throw denied();
        LlmProviderType provider = LlmProviderType.OPENAI;
        String defaultUrl;
        Map<String, String> headers = Map.of();
        switch (connector) {
            case "openai" -> defaultUrl = "https://api.openai.com/v1/chat/completions";
            case "groq" -> defaultUrl = "https://api.groq.com/openai/v1/chat/completions";
            case "mistral" -> defaultUrl = "https://api.mistral.ai/v1/chat/completions";
            case "anthropic" -> {
                provider = LlmProviderType.ANTHROPIC;
                defaultUrl = "https://api.anthropic.com/v1/messages";
            }
            case "gemini" -> {
                provider = LlmProviderType.GEMINI;
                if (model == null || !model.matches("[A-Za-z0-9._-]+")) throw denied();
                defaultUrl = "https://generativelanguage.googleapis.com/v1beta/models/" + model
                        + (stream ? ":streamGenerateContent?alt=sse" : ":generateContent");
            }
            case "azure_openai" -> {
                defaultUrl = secrets.get("baseUrl");
                URI stored = parseHttps(defaultUrl);
                // The credential owner must configure a specific Azure resource; not a generic proxy.
                if (!stored.getHost().matches("(?i)[a-z0-9][a-z0-9-]*\\.openai\\.azure\\.com")) throw denied();
                headers = Map.of("api-key", key);
                key = null; // Azure API-key authentication must not send a second bearer token.
            }
            default -> throw denied();
        }
        URI expected = parseHttps(defaultUrl);
        URI actual = override == null || override.isBlank() ? expected : parseHttps(override);
        if (!expected.getHost().equalsIgnoreCase(actual.getHost())) throw denied();
        return new LlmCredentialBinding(provider, actual, key, headers);
    }

    public void requireMatchingOrigin(URI actual) {
        URI validated = parseHttps(actual.toString());
        if (!endpoint.getHost().equalsIgnoreCase(validated.getHost())) throw denied();
    }

    private static URI parseHttps(String url) {
        if (url == null || url.isBlank()) throw denied();
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException ignored) {
            throw denied();
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                || (uri.getPort() != -1 && uri.getPort() != 443)) throw denied();
        return uri;
    }

    @Override
    public String toString() {
        return "LlmCredentialBinding[providerType=" + providerType + "]";
    }

    private static IllegalArgumentException denied() {
        return new IllegalArgumentException("AI provider credential or endpoint is not authorized");
    }
}
