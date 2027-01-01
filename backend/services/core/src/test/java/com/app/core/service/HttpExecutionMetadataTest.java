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
                "nested", Map.of("echo", "encoded-basic-value proxy-credential", "number", 42)));
        assertThat(result.details().getHeaders()).containsExactlyEntriesOf(Map.of("Content-Type", "application/json"));
        assertThat(result.details().getBody()).isEqualTo(Map.of(
                "ordinary", List.of("value", 42, true),
                "nested", Map.of("echo", "[REDACTED] [REDACTED]", "number", 42)));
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

    @Test
    void shortSecretsMaskDelimitedEchoesWithoutChangingUnrelatedValues() {
        HttpExecutionMetadata metadata = new HttpExecutionMetadata();
        metadata.addCredentialValue("x");
        metadata.addCredentialValue("1234");
        var result = metadata.response(HttpStatus.OK, new HttpHeaders(), Map.of(
                "ordinary", "regular 42", "echo", "token=x&pin=1234", "plain", "x"));
        assertThat(result.withheld()).isFalse();
        assertThat(result.output().get("body")).isEqualTo(Map.of(
                "ordinary", "regular 42", "echo", "token=[REDACTED]&pin=[REDACTED]", "plain", "[REDACTED]"));
    }

    @Test
    void potentiallyCollidingJsonKeysWithKnownSecretsWithholdWholeResponse() {
        HttpExecutionMetadata metadata = new HttpExecutionMetadata();
        metadata.addCredentialValues(List.of("credential-first", "credential-second"));
        // Renaming both would create the same [REDACTED] key and silently discard a value.
        var result = metadata.response(HttpStatus.OK, new HttpHeaders(), Map.of(
                "credential-first", 1, "credential-second", 2, "ordinary", "data"));
        assertWithheld(result);
    }

    @Test
    void numericAndBooleanCredentialCollisionsWithholdRatherThanMutateType() {
        HttpExecutionMetadata numeric = new HttpExecutionMetadata();
        numeric.addCredentialValue("1");
        assertWithheld(numeric.response(HttpStatus.OK, new HttpHeaders(), Map.of("number", 1)));
        HttpExecutionMetadata bool = new HttpExecutionMetadata();
        bool.addCredentialValue("true");
        assertWithheld(bool.response(HttpStatus.OK, new HttpHeaders(), Map.of("flag", true)));
    }

    @Test
    void ambiguousEmbeddedShortOccurrencesAndDynamicHeaderNamesAreWithheld() {
        HttpExecutionMetadata metadata = new HttpExecutionMetadata();
        metadata.addCredentialValue("xyz");
        assertWithheld(metadata.response(HttpStatus.OK, new HttpHeaders(), "ordinary-xyztext"));
        HttpHeaders headers = new HttpHeaders();
        headers.add("X-xyz-dynamic", "ordinary-value");
        assertWithheld(metadata.response(HttpStatus.OK, headers, "ordinary"));
    }

    @Test
    void corsCapabilityDeclarationIsNotASecretAndNormalBooleansRemainBooleans() {
        HttpExecutionMetadata metadata = new HttpExecutionMetadata();
        metadata.addCredentialValue("real-long-secret");
        HttpHeaders headers = new HttpHeaders();
        headers.add("Access-Control-Allow-Credentials", "true");
        headers.add("X-Next-Page-Token", "cursor");
        var result = metadata.response(HttpStatus.OK, headers, Map.of("flag", true));
        assertThat(result.withheld()).isFalse();
        assertThat(result.output().get("body")).isEqualTo(Map.of("flag", true));
        @SuppressWarnings("unchecked") Map<String, String> outputHeaders = (Map<String, String>) result.output().get("headers");
        assertThat(outputHeaders).containsEntry("Access-Control-Allow-Credentials", "true")
                .containsEntry("X-Next-Page-Token", "cursor");
    }

    private static void assertWithheld(HttpExecutionMetadata.ResponseProjection result) {
        assertThat(result.withheld()).isTrue();
        assertThat(result.details().getBody()).isNull();
        assertThat(result.output()).isEmpty();
    }

}
