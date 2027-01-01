package com.app.api.audit;

import com.app.api.config.AuthProperties;
import com.app.api.context.AuthContext;
import com.app.api.context.OrganizationContext;
import com.app.common.auth.AuthMode;
import com.app.persistence.admission.CanonicalRequestAuditStore.Result;
import com.app.persistence.admission.CanonicalRequestAuditStore.Route;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.bson.types.ObjectId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.util.Objects;
import java.util.function.Supplier;

/** Handler identity rather than raw URI matching prevents matrix/path normalization bypasses. */
final class SensitiveRequestAuditInterceptor implements HandlerInterceptor {
    private static final Logger LOG = LoggerFactory.getLogger(SensitiveRequestAuditInterceptor.class);
    private static final String HANDOFF_ATTRIBUTE = SensitiveRequestAuditInterceptor.class.getName() + ".committed";
    private final Supplier<AuthMode> authMode;
    private final Writer writer;

    @FunctionalInterface
    interface Writer {
        Result record(Route route, ObjectId actor, String organization, String sessionDigest);
    }

    private record CommittedHandoff(Route route) {}

    SensitiveRequestAuditInterceptor(AuthProperties auth, Writer writer) {
        this(Objects.requireNonNull(auth)::getMode, writer);
    }

    SensitiveRequestAuditInterceptor(Supplier<AuthMode> authMode, Writer writer) {
        this.authMode = Objects.requireNonNull(authMode);
        this.writer = Objects.requireNonNull(writer);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        if (!(handler instanceof HandlerMethod method)) return true;
        var selected = method.getMethodAnnotation(AuditedRequestHandoff.class);
        if (selected == null) return true;
        response.setHeader("Cache-Control", "no-store");
        // Existing explicit local DEMO mode is outside the OAuth production audit boundary.
        // Not a configurable audit-disable switch within OAuth.
        AuthMode mode = authMode.get();
        if (mode == AuthMode.DEMO) return true;
        if (mode != AuthMode.OAUTH) return unavailable(response);

        // Initial dispatch must commit. The servlet's internal async result redispatch
        // (e.g. SSE) reuses its own request marker, not client-controlled input.
        if (request.getDispatcherType() == DispatcherType.ASYNC
                && request.getAttribute(HANDOFF_ATTRIBUTE) instanceof CommittedHandoff completed
                && completed.route() == selected.value()) return true;

        var actor = AuthContext.currentUserIdOrNull();
        var organization = OrganizationContext.getOrganizationId();
        var sessionDigest = AuthContext.getSessionId();
        if (actor == null || organization == null || sessionDigest == null) return denied(response);

        Result result;
        try {
            result = writer.record(selected.value(), actor, organization, sessionDigest);
        } catch (RuntimeException unavailable) {
            // No exception message, stack, request, session or actor in operational logs.
            return unavailable(response);
        }
        if (result == Result.DENIED) return denied(response);
        if (result != Result.COMMITTED) {
            if (result == Result.RECONCILIATION_REQUIRED) {
                LOG.warn("Canonical request audit commit uncertain; handler not invoked.");
            }
            return unavailable(response);
        }
        request.setAttribute(HANDOFF_ATTRIBUTE, new CommittedHandoff(selected.value()));
        return true;
    }

    private static boolean denied(HttpServletResponse response) throws IOException {
        return reject(response, HttpServletResponse.SC_UNAUTHORIZED, "{\"message\":\"Sign in required.\"}");
    }

    private static boolean unavailable(HttpServletResponse response) throws IOException {
        return reject(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                "{\"message\":\"Request temporarily unavailable.\"}");
    }

    private static boolean reject(HttpServletResponse response, int status, String body) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-store");
        response.getWriter().write(body);
        return false;
    }
}
