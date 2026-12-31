package com.app.api.service.auth;

import com.app.api.config.AuthProperties;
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

    private AuthProperties authProperties;
    private UserAuthService service;

    @BeforeEach
    void setUp() {
        authProperties = new AuthProperties();
        service = new UserAuthService(userAccountRepository, organizationRepository, membershipService, authProperties);
        lenient().when(userAccountRepository.save(any(UserAccount.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void verifiedEmailInPlatformAdminList_grantsPlatformAdmin() {
        authProperties.setPlatformAdminEmails(List.of("Admin@Example.com"));

        UserAccount user = service.upsertOAuthUser("sub-1", "admin@example.com", true, "Admin", null);

        assertThat(user.isPlatformAdmin()).isTrue();
    }

    @Test
    void unverifiedEmailInPlatformAdminList_doesNotGrantPlatformAdmin() {
        authProperties.setPlatformAdminEmails(List.of("admin@example.com"));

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
    void firstUser_becomesPlatformAdminOnlyWhenBootstrapFlagIsSet() {
        authProperties.setBootstrapFirstUserAsPlatformAdmin(true);

        UserAccount user = service.upsertOAuthUser("sub-1", "first@example.com", false, "First", null);

        assertThat(user.isPlatformAdmin()).isTrue();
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
