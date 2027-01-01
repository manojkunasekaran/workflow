package com.app.api.service.auth;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

import static org.junit.jupiter.api.Assertions.*;

class CredentialAuthResolverTest {
    private final CredentialAuthResolver resolver = new CredentialAuthResolver();

    @Test
    void rejectsCredentialBackedPollingWithoutAddingAnyHeadersOrEchoingIdentifiers() {
        HttpHeaders headers = new HttpHeaders();
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> resolver.applyAuth("synthetic-private-credential-id", "synthetic-private-org", headers));
        assertEquals("Credential-backed polling is unavailable.", failure.getMessage());
        assertTrue(headers.isEmpty());
    }

    @Test
    void anonymousPollingDoesNotReceiveAuthorizationHeaders() {
        HttpHeaders headers = new HttpHeaders();
        resolver.applyAuth(null, "synthetic-org", headers);
        resolver.applyAuth(" ", "synthetic-org", headers);
        assertTrue(headers.isEmpty());
    }
}
