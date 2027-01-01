package com.app.api.service.auth;

import com.app.api.config.AuthProperties;
import com.app.api.service.WorkflowSourceWriteGuard;
import com.app.persistence.repository.AuthSessionRepository;
import com.app.persistence.admission.GuardedOidcSessionWriter;
import com.app.common.entity.Organization;
import com.app.common.auth.OrganizationRole;
import org.mockito.ArgumentCaptor;
import static org.mockito.Mockito.*;
import com.app.common.auth.AuthMode;
import com.app.common.auth.SignInMethod;
import com.app.common.auth.AuthenticationProtocol;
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
    private static final String EPOCH = "00000000-0000-0000-0000-000000000001";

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
                sourceWriteGuard, authSessionRepository, Optional.empty());
        lenient().when(userAccountRepository.save(any(UserAccount.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void verifiedEmailInPlatformAdminList_grantsPlatformAdmin() {
        authProperties.setPlatformAdminIdentities(List.of("sub-1=Admin@Example.com"));

        UserAccount user = upsertSigned("sub-1", "admin@example.com", true, "Admin", null);

        assertThat(user.isPlatformAdmin()).isTrue();
    }

    @Test
    void unverifiedEmailInPlatformAdminList_doesNotGrantPlatformAdmin() {
        authProperties.setPlatformAdminIdentities(List.of("sub-1=admin@example.com"));

        UserAccount user = upsertSigned("sub-1", "admin@example.com", false, "Admin", null);

        assertThat(user.isPlatformAdmin()).isFalse();
    }

    @Test
    void firstUser_isNotPlatformAdminByDefault() {
        UserAccount user = upsertSigned("sub-1", "first@example.com", true, "First", null);

        assertThat(authProperties.isBootstrapFirstUserAsPlatformAdmin()).isFalse();
        assertThat(user.isPlatformAdmin()).isFalse();
    }

    @Test
    void firstUserBootstrapConfigurationRejectedAndNeverGrantsAuthority() {
        authProperties.setBootstrapFirstUserAsPlatformAdmin(true);
        assertThrows(IllegalStateException.class, authProperties::validatePlatformAdminPolicy);
        UserAccount user = upsertSigned("sub-1", "first@example.com", false, "First", null);
        assertThat(user.isPlatformAdmin()).isFalse();
    }

    @Test
    void wrongSubjectAndLegacyEmailOnlyNeverGrantAuthority() {
        authProperties.setPlatformAdminIdentities(List.of("expected=admin@example.com"));
        assertThat(upsertSigned("other", "admin@example.com", true, "Other", null).isPlatformAdmin()).isFalse();
        authProperties.setPlatformAdminEmails(List.of("admin@example.com"));
        assertThrows(IllegalStateException.class, authProperties::validatePlatformAdminPolicy);
        assertThat(upsertSigned("expected", "admin@example.com", true, "Admin", null).isPlatformAdmin()).isFalse();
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
        account.setAuthenticationProtocol(AuthenticationProtocol.OIDC_ID_TOKEN_V1);
        account.setAuthenticationGrantEpoch(EPOCH);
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
    void policyDeniedOperatorCannotProceedOrDeleteSessionsOutsideTheGuardedWriter() {
        ObjectId id = new ObjectId();
        var account = new UserAccount();
        account.setId(id);
        account.setSignInMethod(SignInMethod.OAUTH);
        account.setAuthenticationProtocol(AuthenticationProtocol.OIDC_ID_TOKEN_V1);
        account.setAuthenticationGrantEpoch(EPOCH);
        account.setProviderUserId("sub-1");
        account.setEmail("admin@example.com");
        account.setOauthEmailVerified(true);
        account.setPlatformAdmin(true);
        authProperties.setPlatformAdminIdentities(List.of());
        when(userAccountRepository.findById(id)).thenReturn(Optional.of(account));
        doThrow(new com.app.api.exception.WorkflowSourceWriterUnavailableException())
                .when(sourceWriteGuard).requireLegacyWrites();
        var writer = mock(GuardedOidcSessionWriter.class);
        when(writer.revokeObservedOperatorGrant(id, EPOCH, "sub-1", "admin@example.com", true))
                .thenReturn(GuardedOidcSessionWriter.Status.RECONCILIATION_REQUIRED);
        var guarded = new UserAuthService(userAccountRepository, organizationRepository, membershipService,
                authProperties, sourceWriteGuard, authSessionRepository, Optional.of(writer));

        assertThrows(UnauthorizedException.class, () -> guarded.requireUser(id));

        verify(writer).revokeObservedOperatorGrant(id, EPOCH, "sub-1", "admin@example.com", true);
        verifyNoInteractions(authSessionRepository, membershipService);
    }

    @Test
    void ordinaryOAuthSignupCreatesOnlyIsolatedTenantAndDoesNotGrantGlobalAuthority() {
        UserAccount user = upsertSigned("sub-1", "person@example.com", true, "Person", null);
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
        UserAccount user = upsertSigned("sub-1", "person@example.com", true, "Person", null);
        String orgId = "personal-" + user.getId().toHexString();
        when(userAccountRepository.findBySignInMethodAndProviderUserId(SignInMethod.OAUTH, "sub-1"))
                .thenReturn(Optional.of(user));
        when(membershipService.listOrganizationsForUser(user, false)).thenReturn(List.of(
                new com.app.api.dto.AuthOrganizationSummary(orgId, "Person Organization", OrganizationRole.ORGANIZATION_ADMIN)));
        String previousEpoch = user.getAuthenticationGrantEpoch();
        UserAccount repeated = upsertSigned("sub-1", "person@example.com", true, "Person", null);
        assertThat(repeated.getId()).isEqualTo(user.getId());
        assertThat(repeated.getAuthenticationGrantEpoch()).isEqualTo(previousEpoch);
        verify(organizationRepository, times(1)).insert(any(Organization.class));
        verify(membershipService, times(1)).addMembership(user.getId(), orgId, OrganizationRole.ORGANIZATION_ADMIN);
    }

    @Test
    void duplicateConcurrentProviderAccountInsertFailsBeforeAnyTenantProvisioning() {
        when(userAccountRepository.save(any(UserAccount.class)))
                .thenThrow(new org.springframework.dao.DuplicateKeyException("private duplicate identity"));
        assertThat(org.junit.jupiter.api.Assertions.assertThrows(UnauthorizedException.class,
                () -> upsertSigned("same-sub", "person@example.com", true, "Person", null)))
                .hasMessageNotContaining("private duplicate identity").hasNoCause();
        verifyNoInteractions(membershipService, organizationRepository, authSessionRepository);
    }

    @Test
    void verifiedOperatorDoesNotAcquireReservedMembershipAndReauthRevokesFormerSessions() {
        authProperties.setPlatformAdminIdentities(List.of("sub-1=admin@example.com"));
        UserAccount operator = upsertSigned("sub-1", "admin@example.com", true, "Admin", null);
        assertThat(operator.isPlatformAdmin()).isTrue();
        verifyNoInteractions(membershipService, organizationRepository);
        verify(authSessionRepository).deleteByUserId(operator.getId());
        authProperties.setPlatformAdminIdentities(List.of());
        when(userAccountRepository.findBySignInMethodAndProviderUserId(SignInMethod.OAUTH, "sub-1"))
                .thenReturn(Optional.of(operator));
        String priorEpoch = operator.getAuthenticationGrantEpoch();
        var demoted = upsertSigned("sub-1", "admin@example.com", true, "Admin", null);
        assertThat(demoted.isPlatformAdmin()).isFalse();
        assertThat(demoted.getAuthenticationGrantEpoch()).isNotEqualTo(priorEpoch);
        verify(authSessionRepository, times(2)).deleteByUserId(operator.getId());
    }

    @Test
    void sourceWriterInterlockDeniesBeforeAnyIdentityOrMembershipWrite() {
        doThrow(new com.app.api.exception.WorkflowSourceWriterUnavailableException())
                .when(sourceWriteGuard).requireLegacyWrites();
        assertThrows(com.app.api.exception.WorkflowSourceWriterUnavailableException.class,
                () -> upsertSigned("sub", "a@example.com", true, "A", null));
        verifyNoInteractions(userAccountRepository, membershipService, organizationRepository, authSessionRepository);
    }

    @Test
    void sessionAndAccountGrantEpochMustMatchAndOlderProtocolIsNeverUpgradedInPlace() {
        var account = upsertSigned("sub-1", "person@example.com", true, "Person", null);
        when(userAccountRepository.findById(account.getId())).thenReturn(Optional.of(account));
        var session = new com.app.common.entity.AuthSession();
        session.setUserId(account.getId());
        assertThrows(UnauthorizedException.class, () -> service.requireUser(session));
        session.setAuthenticationProtocol(AuthenticationProtocol.OIDC_ID_TOKEN_V1);
        session.setAuthenticationGrantEpoch(account.getAuthenticationGrantEpoch());
        assertThat(service.requireUser(session)).isSameAs(account);
        account.setAuthenticationGrantEpoch(EPOCH);
        assertThrows(UnauthorizedException.class, () -> service.requireUser(session));
        account.setAuthenticationProtocol(null);
        session.setAuthenticationGrantEpoch(EPOCH);
        assertThrows(UnauthorizedException.class, () -> service.requireUser(session));
    }

    private static final com.nimbusds.jose.jwk.RSAKey TEST_SIGNING_KEY = syntheticSigningKey();

    private static com.nimbusds.jose.jwk.RSAKey syntheticSigningKey() {
        try { return GoogleOidcTestFixtures.key("user-auth-fixture"); }
        catch (Exception failure) { throw new ExceptionInInitializerError(failure); }
    }

    private UserAccount upsertSigned(String subject, String email, boolean verified, String displayName, String picture) {
        OAuthSignInService.VerifiedOAuthIdentity identity;
        try {
            String state = AuthTokens.newToken(), verifier = AuthTokens.newToken();
            var claims = GoogleOidcTestFixtures.claims(java.time.Instant.now(), AuthTokens.oidcNonce(state, verifier))
                    .subject(subject).audience(authProperties.getOauth().getClientId())
                    .claim("email", email).claim("email_verified", verified).build();
            String token = GoogleOidcTestFixtures.signed(TEST_SIGNING_KEY, TEST_SIGNING_KEY.getKeyID(), claims);
            var template = new org.springframework.web.client.RestTemplate();
            var server = org.springframework.test.web.client.MockRestServiceServer.bindTo(template).build();
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo("https://oauth2.googleapis.com/token"))
                    .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess(
                            mapper.writeValueAsString(java.util.Map.of("access_token", GoogleOidcTestFixtures.ACCESS, "id_token", token)),
                            org.springframework.http.MediaType.APPLICATION_JSON));
            server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo(
                            GoogleOidcIdentityVerifier.JWKS.toString()))
                    .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess(
                            GoogleOidcTestFixtures.jwks(TEST_SIGNING_KEY), org.springframework.http.MediaType.APPLICATION_JSON));
            var profile = new java.util.HashMap<String, Object>();
            profile.put("sub", subject);
            profile.put("email", email);
            profile.put("email_verified", verified);
            if (displayName != null) profile.put("name", displayName);
            if (picture != null) profile.put("picture", picture);
            server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo(
                            "https://www.googleapis.com/oauth2/v3/userinfo"))
                    .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess(
                            mapper.writeValueAsString(profile), org.springframework.http.MediaType.APPLICATION_JSON));
            var request = new org.springframework.mock.web.MockHttpServletRequest();
            request.setCookies(new jakarta.servlet.http.Cookie(authProperties.getOauthStateCookieName(), state),
                    new jakarta.servlet.http.Cookie(authProperties.getOauthPkceCookieName(), verifier));
            identity = new OAuthSignInService(authProperties, new org.springframework.mock.env.MockEnvironment(), template)
                    .exchangeCodeAndFetchProfile("synthetic-code", state, request, new org.springframework.mock.web.MockHttpServletResponse());
            server.verify();
        } catch (Exception failure) {
            throw new AssertionError("Synthetic signed identity fixture failed", failure);
        }
        return service.upsertOAuthUser(identity);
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
        assertThrows(UnauthorizedException.class, () -> service.requireUser(id)); // legacy provenance
        account.setAuthenticationProtocol(AuthenticationProtocol.OIDC_ID_TOKEN_V1);
        account.setAuthenticationGrantEpoch(EPOCH);
        assertThat(service.requireUser(id)).isSameAs(account);
        authProperties.setMode(AuthMode.DEMO);
        account.setSignInMethod(SignInMethod.DEMO);
        account.setAuthenticationProtocol(AuthenticationProtocol.DEMO_V1);
        account.setAuthenticationGrantEpoch(null);
        assertThat(service.requireUser(id)).isSameAs(account);
    }
}
