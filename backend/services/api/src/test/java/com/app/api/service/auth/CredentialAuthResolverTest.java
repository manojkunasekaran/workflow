package com.app.api.service.auth;

import com.app.crypto.util.EncryptionService;
import com.app.persistence.connector.ConnectorRegistry;
import com.app.persistence.repository.IntegrationCredentialRepository;
import com.app.api.service.ConnectorOAuthPlatformService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.web.client.RestTemplate;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CredentialAuthResolverTest {

    @Mock
    private IntegrationCredentialRepository credentialRepository;

    @Mock
    private CredentialLookup credentialLookup;

    @Mock
    private ConnectorRegistry connectorRegistry;

    @Mock
    private EncryptionService encryptionService;

    @Mock
    private RestTemplate restTemplate;

    @Mock
    private ConnectorOAuthPlatformService platformOAuthService;

    @InjectMocks
    private CredentialAuthResolver resolver;

    @Test
    void applyAuth_credentialOfAnotherOrganizationIsNotFoundAndNoHeaderIsAdded() {
        when(credentialLookup.findUsable("cred-1", "org-b")).thenReturn(Optional.empty());
        HttpHeaders headers = new HttpHeaders();

        assertThrows(IllegalArgumentException.class, () -> resolver.applyAuth("cred-1", "org-b", headers));

        verifyNoInteractions(encryptionService, restTemplate);
        assertNull(headers.getFirst(HttpHeaders.AUTHORIZATION));
    }
}
