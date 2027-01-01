package com.app.api.service.auth;

import com.app.api.config.AuthProperties;
import com.app.api.service.WorkflowSourceWriteGuard;
import com.app.persistence.repository.AuthSessionRepository;
import com.app.common.entity.Organization;
import com.app.common.auth.OrganizationRole;
import org.mockito.ArgumentCaptor;
import static org.mockito.Mockito.*;
import com.app.common.auth.AuthMode;
import com.app.common.auth.SignInMethod;
import com.app.common.entity.UserAccount;
import com.app.common.exception.UnauthorizedException;
import org.bson.types.ObjectId;
import com.app.persistence.repository.OrganizationRepository;
import com.app.persistence.repository.UserAccountRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UserAuthServiceTest {

    @Mock
    private UserAccountRepository userAccountRepository;

    @Mock
    private OrganizationRepository organizationRepository;

    @Mock
    private OrganizationMembershipService membershipService;

    @Mock private WorkflowSourceWriteGuard sourceWriteGuard;
    @Mock private AuthSessionRepository authSessionRepository;
    private AuthProperties authProperties;
    private UserAuthService service;

    @BeforeEach
    void setUp() {
        authProperties = new AuthProperties();
        authProperties.getOauth().setClientId("synthetic-client");
        authProperties.getOauth().setClientSecret("synthetic-secret");
        service = new UserAuthService(userAccountRepository, organizationRepository, membershipService, authProperties,
                sourceWriteGuard, authSessionRepository);
        lenient().when(userAccountRepository.save(any(UserAccount.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void verifiedEmailInPlatformAdminList_grantsPlatformAdmin() {
        authProperties.setPlatformAdminIdentities(List.of("sub-1=Admin@Example.com"));

        UserAccount user = service.upsertOAuthUser("sub-1", "admin@example.com", true, "Admin", null);

        assertThat(user.isPlatformAdmin()).isTrue();
    }

    @Test
    void unverifiedEmailInPlatformAdminList_doesNotGrantPlatformAdmin() {
        authProperties.setPlatformAdminIdentities(List.of("sub-1=admin@example.com"));

        UserAccount user = service.upsertOAuthUser("sub-1", "admin@example.com", false, "Admin", null);

        assertThat(user.isPlatformAdmin()).isFalse();
    }

    @Test
    void firstUser_isNotPlatformAdminByDefault() {
        UserAccount user = service.upsertOAuthUser("sub-1", "first@example.com", true, "First", null);

        assertThat(authProperties.isBootstrapFirstUserAsPlatformAdmin()).isFalse();
        assertThat(user.isPlatformAdmin()).isFalse();
    }

    @Test
    void firstUserBootstrapConfigurationRejectedAndNeverGrantsAuthority() {
        authProperties.setBootstrapFirstUserAsPlatformAdmin(true);
        assertThrows(IllegalStateException.class, authProperties::validatePlatformAdminPolicy);
        UserAccount user = service.upsertOAuthUser("sub-1", "first@example.com", false, "First", null);
        assertThat(user.isPlatformAdmin()).isFalse();
    }

    @Test
    void wrongSubjectAndLegacyEmailOnlyNeverGrantAuthority() {
        authProperties.setPlatformAdminIdentities(List.of("expected=admin@example.com"));
        assertThat(service.upsertOAuthUser("other", "admin@example.com", true, "Other", null).isPlatformAdmin()).isFalse();
        authProperties.setPlatformAdminEmails(List.of("admin@example.com"));
        assertThrows(IllegalStateException.class, authProperties::validatePlatformAdminPolicy);
        assertThat(service.upsertOAuthUser("expected", "admin@example.com", true, "Admin", null).isPlatformAdmin()).isFalse();
    }

    @Test
    void oauthConfigRequiresSecureCompatibleCookiesBoundedTtlAndBothCredentials() {
        var properties = new AuthProperties();
        assertThat(properties.isOauthSignInAvailable()).isFalse();
        properties.getOauth().setClientId("client");
        assertThat(properties.isOauthSignInAvailable()).isFalse();
        properties.getOauth().setClientSecret("synthetic-secret");
        assertThat(properties.isOauthSignInAvailable()).isTrue();
        properties.getCookie().setSecure(false);
        assertThrows(IllegalStateException.class, properties::validatePlatformAdminPolicy);
        properties.getCookie().setSecure(true);
        properties.getCookie().setSameSite("None");
        assertThrows(IllegalStateException.class, properties::validatePlatformAdminPolicy);
        properties.getCookie().setSameSite("Lax");
        properties.setSessionTtl(java.time.Duration.ZERO);
        assertThrows(IllegalStateException.class, properties::validatePlatformAdminPolicy);
        properties.setSessionTtl(java.time.Duration.ofDays(30));
        properties.setOauthStateTtl(java.time.Duration.ofMinutes(11));
        assertThrows(IllegalStateException.class, properties::validatePlatformAdminPolicy);
        properties.setOauthStateTtl(java.time.Duration.ofMinutes(10));
        properties.validatePlatformAdminPolicy();
        properties.setMode(AuthMode.DEMO);
        properties.getCookie().setSecure(false);
        properties.validatePlatformAdminPolicy();
    }

    @Test
    void duplicateOrMalformedIdentityPairsFailStartupValidation() {
        for (var pairs : List.of(List.of("missing-email"), List.of("sub=a@example.com", "sub=b@example.com"),
                List.of("sub=a@example.com", "other=A@example.com"), List.of("sub=invalid email@example.com"))) {
            authProperties.setPlatformAdminIdentities(pairs);
            assertThrows(IllegalStateException.class, authProperties::validatePlatformAdminPolicy);
        }
        authProperties.setPlatformAdminIdentities(List.of("sub-1=admin@example.com"));
        authProperties.validatePlatformAdminPolicy();
    }

    @Test
    void currentPolicyRemovalAndMissingVerifiedClaimDenyStoredAdmin() {
        ObjectId id = new ObjectId();
        UserAccount account = new UserAccount();
        account.setId(id);
        account.setSignInMethod(SignInMethod.OAUTH);
        account.setProviderUserId("sub-1");
        account.setEmail("admin@example.com");
        account.setOauthEmailVerified(true);
        account.setPlatformAdmin(true);
        authProperties.setPlatformAdminIdentities(List.of("sub-1=admin@example.com"));
        when(userAccountRepository.findById(id)).thenReturn(Optional.of(account));
        assertThat(service.requireUser(id).isPlatformAdmin()).isTrue();
        authProperties.setPlatformAdminIdentities(List.of());
        assertThrows(UnauthorizedException.class, () -> service.requireUser(id));
        verify(authSessionRepository).deleteByUserId(id);
        account.setPlatformAdmin(true);
        account.setOauthEmailVerified(null);
        authProperties.setPlatformAdminIdentities(List.of("sub-1=admin@example.com"));
        assertThrows(UnauthorizedException.class, () -> service.requireUser(id));
        verify(authSessionRepository, times(2)).deleteByUserId(id);
    }

    @Test
    void ordinaryOAuthSignupCreatesOnlyIsolatedTenantAndDoesNotGrantGlobalAuthority() {
        UserAccount user = service.upsertOAuthUser("sub-1", "person@example.com", true, "Person", null);
        assertThat(user.isPlatformAdmin()).isFalse();
        assertThat(user.getOauthEmailVerified()).isTrue();
        var orgCaptor = ArgumentCaptor.forClass(Organization.class);
        verify(organizationRepository).insert(orgCaptor.capture());
        String id = "personal-" + user.getId().toHexString();
        assertThat(orgCaptor.getValue().getId()).isEqualTo(id);
        verify(membershipService).addMembership(user.getId(), id, OrganizationRole.ORGANIZATION_ADMIN);
        verify(membershipService, never()).addMembership(any(), eq("platform-admin-org"), any());
        verify(membershipService, never()).addMembership(any(), eq("demo-org"), any());
    }

    @Test
    void repeatedOAuthSignInReusesExistingAccountAndTenant() {
        UserAccount user = service.upsertOAuthUser("sub-1", "person@example.com", true, "Person", null);
        String orgId = "personal-" + user.getId().toHexString();
        when(userAccountRepository.findBySignInMethodAndProviderUserId(SignInMethod.OAUTH, "sub-1"))
                .thenReturn(Optional.of(user));
        when(membershipService.listOrganizationsForUser(user, false)).thenReturn(List.of(
                new com.app.api.dto.AuthOrganizationSummary(orgId, "Person Organization", OrganizationRole.ORGANIZATION_ADMIN)));
        UserAccount repeated = service.upsertOAuthUser("sub-1", "person@example.com", true, "Person", null);
        assertThat(repeated.getId()).isEqualTo(user.getId());
        verify(organizationRepository, times(1)).insert(any(Organization.class));
        verify(membershipService, times(1)).addMembership(user.getId(), orgId, OrganizationRole.ORGANIZATION_ADMIN);
    }

    @Test
    void duplicateConcurrentProviderAccountInsertFailsBeforeAnyTenantProvisioning() {
        when(userAccountRepository.save(any(UserAccount.class)))
                .thenThrow(new org.springframework.dao.DuplicateKeyException("private duplicate identity"));
        assertThat(org.junit.jupiter.api.Assertions.assertThrows(UnauthorizedException.class,
                () -> service.upsertOAuthUser("same-sub", "person@example.com", true, "Person", null)))
                .hasMessageNotContaining("private duplicate identity").hasNoCause();
        verifyNoInteractions(membershipService, organizationRepository, authSessionRepository);
    }

    @Test
    void verifiedOperatorDoesNotAcquireReservedMembershipAndReauthRevokesFormerSessions() {
        authProperties.setPlatformAdminIdentities(List.of("sub-1=admin@example.com"));
        UserAccount operator = service.upsertOAuthUser("sub-1", "admin@example.com", true, "Admin", null);
        assertThat(operator.isPlatformAdmin()).isTrue();
        verifyNoInteractions(membershipService, organizationRepository);
        verify(authSessionRepository).deleteByUserId(operator.getId());
        authProperties.setPlatformAdminIdentities(List.of());
        when(userAccountRepository.findBySignInMethodAndProviderUserId(SignInMethod.OAUTH, "sub-1"))
                .thenReturn(Optional.of(operator));
        assertThat(service.upsertOAuthUser("sub-1", "admin@example.com", true, "Admin", null).isPlatformAdmin()).isFalse();
        verify(authSessionRepository, times(2)).deleteByUserId(operator.getId());
    }

    @Test
    void sourceWriterInterlockDeniesBeforeAnyIdentityOrMembershipWrite() {
        doThrow(new com.app.api.exception.WorkflowSourceWriterUnavailableException())
                .when(sourceWriteGuard).requireLegacyWrites();
        assertThrows(com.app.api.exception.WorkflowSourceWriterUnavailableException.class,
                () -> service.upsertOAuthUser("sub", "a@example.com", true, "A", null));
        verifyNoInteractions(userAccountRepository, membershipService, organizationRepository, authSessionRepository);
    }

    @Test
    void oauthModeAcceptsOnlyAccountWithOauthProvenance() {
        authProperties.setMode(AuthMode.OAUTH);
        ObjectId id = new ObjectId();
        UserAccount account = new UserAccount();
        account.setId(id);
        account.setSignInMethod(SignInMethod.DEMO);
        when(userAccountRepository.findById(id)).thenReturn(Optional.of(account));
        assertThrows(UnauthorizedException.class, () -> service.requireUser(id));
        account.setSignInMethod(null);
        assertThrows(UnauthorizedException.class, () -> service.requireUser(id));
        account.setSignInMethod(SignInMethod.OAUTH);
        assertThat(service.requireUser(id)).isSameAs(account);
        authProperties.setMode(AuthMode.DEMO);
        account.setSignInMethod(SignInMethod.DEMO);
        assertThat(service.requireUser(id)).isSameAs(account);
    }
}
