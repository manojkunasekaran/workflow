package com.app.core.service;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class HttpExecutionMetadataTest {

    @Test
    void knownCredentialEchoesAreMaskedInHeadersAndNestedResponseData() {
        HttpExecutionMetadata metadata = new HttpExecutionMetadata();
        metadata.addCredentialValues(List.of("credential+with space", "1234"));
        HttpHeaders request = new HttpHeaders();
        request.add("Authorization", "Basic encoded-basic-value");
        var requestDetails = metadata.request("https://api.example.com:8443/path?secret=1234", "POST", request);
        assertThat(requestDetails.getUrl()).isEqualTo("https://api.example.com:8443");
        assertThat(requestDetails.getHeaders()).isEmpty();
        assertThat(requestDetails.getBody()).isNull();

        HttpHeaders response = new HttpHeaders();
        response.add("Location", "https://api.example.com?key=credential%2Bwith+space");
        response.add("Proxy-Authorization", "Bearer proxy-credential");
        response.add("Content-Type", "application/json");
        var result = metadata.response(HttpStatus.OK, response, Map.of(
                "ordinary", List.of("value", 42, true),
                "nested", Map.of("credential+with space", "encoded-basic-value proxy-credential", "number", 1234)));
        assertThat(result.details().getHeaders()).containsExactlyEntriesOf(Map.of("Content-Type", "application/json"));
        assertThat(result.details().getBody()).isEqualTo(Map.of(
                "ordinary", List.of("value", 42, true),
                "nested", Map.of("[REDACTED]", "[REDACTED] [REDACTED]", "number", "[REDACTED]")));
        assertThat(result.output().toString()).doesNotContain("credential+with space", "credential%2Bwith+space", "encoded-basic-value", "proxy-credential");
        @SuppressWarnings("unchecked") Map<String, String> outputHeaders = (Map<String, String>) result.output().get("headers");
        assertThat(outputHeaders).containsEntry("Location", "https://api.example.com?key=[REDACTED]")
                .doesNotContainKey("Proxy-Authorization");
    }

    @Test
    void invalidMetadataUrlNeverPreventsActualHttpClientHandling() {
        HttpExecutionMetadata metadata = new HttpExecutionMetadata();
        assertThat(metadata.request("https://api.example.com/{unresolved path}", "GET", new HttpHeaders()).getUrl())
                .isEqualTo("[REDACTED]");
    }
}
