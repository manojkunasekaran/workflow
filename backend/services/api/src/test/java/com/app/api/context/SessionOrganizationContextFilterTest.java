package com.app.api.context;

import com.app.api.service.auth.AuthSessionService;
import com.app.api.service.auth.OrganizationMembershipService;
import com.app.api.service.auth.UserAuthService;
import com.app.common.entity.AuthSession;
import com.app.common.entity.UserAccount;
import com.app.persistence.repository.OrganizationRepository;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SessionOrganizationContextFilterTest {

    @Test
    void platformRouteForMemberIsForbiddenEvenWhenPathIsApiV1Admin() throws Exception {
        AuthSessionService sessions = mock(AuthSessionService.class);
        UserAuthService users = mock(UserAuthService.class);
        AuthSession session = mock(AuthSession.class);
        UserAccount member = mock(UserAccount.class);
        when(sessions.readSessionTokenFromCookie(any(MockHttpServletRequest.class))).thenReturn(Optional.of("token"));
        when(sessions.requireValidSession(anyString())).thenReturn(session);
        when(users.requireUser(any())).thenReturn(member);
        when(member.isPlatformAdmin()).thenReturn(false);

        SessionOrganizationContextFilter filter = new SessionOrganizationContextFilter(
                sessions, users, mock(OrganizationMembershipService.class), mock(OrganizationRepository.class));

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/admin/connections");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        assertEquals(403, response.getStatus());
        verify(chain, never()).doFilter(any(), any());
    }
}
