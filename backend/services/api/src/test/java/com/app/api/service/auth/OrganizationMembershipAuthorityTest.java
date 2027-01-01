package com.app.api.service.auth;

import com.app.api.config.AuthProperties;
import com.app.api.service.WorkflowSourceWriteGuard;
import com.app.common.auth.AuthMode;
import com.app.common.auth.SignInMethod;
import com.app.common.auth.OrganizationRole;
import com.app.common.entity.Organization;
import com.app.common.entity.OrganizationMembership;
import com.app.common.entity.UserAccount;
import com.app.common.exception.AccessDeniedException;
import com.app.persistence.repository.OrganizationMembershipRepository;
import com.app.persistence.repository.OrganizationRepository;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Optional;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OrganizationMembershipAuthorityTest {
    @Test
    void oauthNonOperatorCannotListOrSwitchReservedOrganizationsEvenWithLegacyMemberships() {
        var properties = new AuthProperties();
        properties.setMode(AuthMode.OAUTH);
        var memberships = mock(OrganizationMembershipRepository.class);
        var organizations = mock(OrganizationRepository.class);
        var service = new OrganizationMembershipService(memberships, organizations, properties,
                mock(WorkflowSourceWriteGuard.class));
        var user = new UserAccount();
        user.setId(new ObjectId());
        user.setSignInMethod(SignInMethod.OAUTH);
        var personal = new Organization();
        personal.setId("personal-" + user.getId().toHexString());
        when(memberships.findByUserId(user.getId())).thenReturn(List.of(
                membership(user, "platform-admin-org"), membership(user, "demo-org"),
                membership(user, personal.getId())));
        when(organizations.findById(personal.getId())).thenReturn(Optional.of(personal));
        when(memberships.findByUserIdAndOrganizationId(user.getId(), personal.getId()))
                .thenReturn(Optional.of(membership(user, personal.getId())));
        assertThat(service.listOrganizationsForUser(user, false)).extracting(x -> x.getId())
                .containsExactly(personal.getId());
        assertThatThrownBy(() -> service.assertCanAccessOrganization(user.getId(), "platform-admin-org", false))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> service.assertCanAccessOrganization(user.getId(), "demo-org", false))
                .isInstanceOf(AccessDeniedException.class);
        service.assertCanAccessOrganization(user.getId(), personal.getId(), false);
        verify(memberships, never()).findByUserIdAndOrganizationId(user.getId(), "platform-admin-org");
        verify(organizations, never()).findById("demo-org");
    }

    private OrganizationMembership membership(UserAccount user, String id) {
        var membership = new OrganizationMembership();
        membership.setUserId(user.getId());
        membership.setOrganizationId(id);
        membership.setRole(OrganizationRole.ORGANIZATION_ADMIN);
        return membership;
    }
}
