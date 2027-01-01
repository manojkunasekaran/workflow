package com.app.api.service.auth;

import com.app.api.context.AuthContext;
import com.app.common.entity.CredentialScope;
import com.app.common.entity.IntegrationCredential;
import com.app.persistence.repository.IntegrationCredentialRepository;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CredentialLookupTest {

    @Mock
    private IntegrationCredentialRepository repository;

    @InjectMocks
    private CredentialLookup lookup;

    @AfterEach
    void clearAuthContext() {
        AuthContext.clear();
    }

    @Test
    void orgSharedCredentialOfAnotherOrganizationIsNotFound() {
        when(repository.findByIdAndOrganizationId("cred-1", "org-b")).thenReturn(Optional.empty());
        when(repository.findById("cred-1")).thenReturn(Optional.of(
                credential("cred-1", "org-a", CredentialScope.ORG_SHARED, null)));

        assertTrue(lookup.findUsable("cred-1", "org-b").isEmpty());
    }

    @Test
    void orgSharedCredentialOfOwnOrganizationIsFound() {
        IntegrationCredential shared = credential("cred-1", "org-a", CredentialScope.ORG_SHARED, null);
        when(repository.findByIdAndOrganizationId("cred-1", "org-a")).thenReturn(Optional.of(shared));

        assertEquals(shared, lookup.findUsable("cred-1", "org-a").orElseThrow());
    }

    @Test
    void platformCredentialIsUsableByAnyOrganization() {
        IntegrationCredential platform = credential("cred-p", null, CredentialScope.PLATFORM, null);
        when(repository.findByIdAndOrganizationId("cred-p", "org-b")).thenReturn(Optional.empty());
        when(repository.findById("cred-p")).thenReturn(Optional.of(platform));

        assertEquals(platform, lookup.findUsable("cred-p", "org-b").orElseThrow());
    }

    @Test
    void personalCredentialOfAnotherMemberIsNotFound() {
        AuthContext.set(new ObjectId(), "session-1", false);
        IntegrationCredential others = credential("cred-2", "org-a", CredentialScope.PERSONAL, "someone-else");
        when(repository.findByIdAndOrganizationId("cred-2", "org-a")).thenReturn(Optional.of(others));
        when(repository.findById("cred-2")).thenReturn(Optional.of(others));

        assertTrue(lookup.findUsable("cred-2", "org-a").isEmpty());
    }

    @Test
    void ownPersonalCredentialIsFound() {
        ObjectId me = new ObjectId();
        AuthContext.set(me, "session-1", false);
        IntegrationCredential mine = credential("cred-3", "org-a", CredentialScope.PERSONAL, me.toHexString());
        when(repository.findByIdAndOrganizationId("cred-3", "org-a")).thenReturn(Optional.of(mine));

        assertEquals(mine, lookup.findUsable("cred-3", "org-a").orElseThrow());
    }

    @Test
    void personalCredentialIsNotUsableFromBackgroundWorkWithoutCaller() {
        IntegrationCredential personal = credential("cred-4", "org-a", CredentialScope.PERSONAL, "owner");
        when(repository.findByIdAndOrganizationId("cred-4", "org-a")).thenReturn(Optional.of(personal));
        when(repository.findById("cred-4")).thenReturn(Optional.of(personal));

        assertTrue(lookup.findUsable("cred-4", "org-a").isEmpty());
    }

    private static IntegrationCredential credential(String id, String org, CredentialScope scope, String userId) {
        IntegrationCredential credential = new IntegrationCredential();
        credential.setId(id);
        credential.setOrganizationId(org);
        credential.setCredentialScope(scope);
        credential.setUserId(userId);
        return credential;
    }
}
