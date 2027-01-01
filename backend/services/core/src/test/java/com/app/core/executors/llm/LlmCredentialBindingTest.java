package com.app.core.executors.llm;

import com.app.common.entity.CredentialScope;
import com.app.common.entity.IntegrationCredential;
import com.app.core.model.llm.LlmRequestContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmCredentialBindingTest {
    private static final String KEY = "synthetic-test-token";
    private IntegrationCredential credential(String connector) {
        IntegrationCredential credential = new IntegrationCredential();
        credential.setConnectorId(connector);
        credential.setOrganizationId("org");
        credential.setUserId("actor");
        credential.setCredentialScope(CredentialScope.PERSONAL);
        credential.setCredentials(Map.of("apiKey", KEY));
        return credential;
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://api.openai.com/v1/chat/completions", "https://evil.example/v1",
            "https://api.openai.com.evil.example/v1", "https://api.openai.com@evil.example/v1",
            "https://evil@api.openai.com/v1", "https://api.openai.com:444/v1",
            "https://api.openai.com/v1#fragment", "https://127.0.0.1/v1", "https://[::1]/v1"})
    void rejectsUnexpectedOrigins(String url) {
        assertThatThrownBy(() -> LlmCredentialBinding.resolve(credential("openai"), "org", "actor",
                url, "gpt-test", false)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining(KEY).hasMessageNotContaining(url);
    }

    @Test
    void openAiRequestBindsKeyToCanonicalOrigin() throws Exception {
        var binding = LlmCredentialBinding.resolve(credential("openai"), "org", "actor", null, "gpt-test", false);
        var adapter = new OpenAiProviderAdapter(new ObjectMapper());
        var request = adapter.buildRequest(context(binding));
        assertThat(request.uri()).isEqualTo(URI.create("https://api.openai.com/v1/chat/completions"));
        assertThat(request.headers().firstValue("Authorization")).contains("Bearer " + KEY);
        binding.requireMatchingOrigin(request.uri());
        assertThatThrownBy(() -> binding.requireMatchingOrigin(URI.create("https://example.com")))
                .isInstanceOf(IllegalArgumentException.class);
        var override = LlmCredentialBinding.resolve(credential("openai"), "org", "actor",
                "https://API.OPENAI.COM:443/v1/chat/completions", "gpt-test", false);
        override.requireMatchingOrigin(override.endpoint());
    }

    @Test
    void azureRequiresStoredResourceAndUsesOnlyApiKey() throws Exception {
        IntegrationCredential azure = credential("azure_openai");
        azure.setCredentials(Map.of("apiKey", KEY, "baseUrl",
                "https://tenant.openai.azure.com/openai/deployments/test/chat/completions?api-version=2024-02-01"));
        assertThatThrownBy(() -> LlmCredentialBinding.resolve(azure, "org", "actor",
                "https://another.openai.azure.com/v1", "test", false)).isInstanceOf(IllegalArgumentException.class);
        var binding = LlmCredentialBinding.resolve(azure, "org", "actor", null, "test", false);
        var request = new OpenAiProviderAdapter(new ObjectMapper()).buildRequest(context(binding));
        assertThat(request.headers().firstValue("api-key")).contains(KEY);
        assertThat(request.headers().firstValue("Authorization")).isEmpty();
        assertThat(request.uri().getHost()).isEqualTo("tenant.openai.azure.com");
        azure.setCredentials(Map.of("apiKey", KEY, "baseUrl", "https://tenant.openai.azure.com.evil.example"));
        assertThatThrownBy(() -> LlmCredentialBinding.resolve(azure, "org", "actor", null, "test", false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void geminiUsesHeaderNotQuery() throws Exception {
        var binding = LlmCredentialBinding.resolve(credential("gemini"), "org", "actor",
                null, "gemini-test", true);
        var request = new GeminiProviderAdapter(new ObjectMapper()).buildRequest(context(binding));
        assertThat(request.uri().toString()).endsWith(":streamGenerateContent?alt=sse").doesNotContain(KEY);
        assertThat(request.headers().firstValue("x-goog-api-key")).contains(KEY);
    }

    @Test
    void scopeAndOwnershipFailClosed() {
        IntegrationCredential personal = credential("openai");
        assertThatThrownBy(() -> LlmCredentialBinding.resolve(personal, "other", "actor", null, "test", false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LlmCredentialBinding.resolve(personal, "org", "other", null, "test", false))
                .isInstanceOf(IllegalArgumentException.class);
        personal.setCredentialScope(CredentialScope.ORG_SHARED);
        assertThat(LlmCredentialBinding.resolve(personal, "org", "other", null, "test", false)).isNotNull();
        personal.setCredentialScope(CredentialScope.PLATFORM);
        assertThatThrownBy(() -> LlmCredentialBinding.resolve(personal, "org", "actor", null, "test", false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LlmCredentialBinding.resolve(null, "org", "actor", null, "test", false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LlmCredentialBinding.resolve(credential(null), "org", "actor", null, "test", false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private LlmRequestContext context(LlmCredentialBinding binding) {
        return LlmRequestContext.builder().baseUrl(binding.endpoint().toString())
                .apiKey(binding.apiKey()).extraHeaders(binding.extraHeaders()).model("test").build();
    }
}
