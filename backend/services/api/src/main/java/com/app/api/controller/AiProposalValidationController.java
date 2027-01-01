package com.app.api.controller;

import com.app.api.audit.AuditedRequestHandoff;
import com.app.api.config.AuthProperties;
import com.app.api.context.AuthContext;
import com.app.api.context.OrganizationContext;
import com.app.api.service.AiProposalValidationService;
import com.app.common.auth.AuthMode;
import com.app.common.model.ai.AiDraftProposalParser;
import com.app.persistence.admission.AiProposalValidationStore;
import com.app.persistence.admission.CanonicalRequestAuditStore.Route;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Set;

/** Bounded, review-only validation of a supplied skeleton, not model generation. */
@RestController
@RequestMapping("/workflows")
public class AiProposalValidationController {
    private static final int MAX_BYTES = AiDraftProposalParser.Limits.defaults().maxBytes();
    private final AuthProperties auth;
    private final AiProposalValidationService service;

    public AiProposalValidationController(AuthProperties auth, AiProposalValidationService service) {
        this.auth = auth;
        this.service = service;
    }

    @PostMapping(value = "/{workflowId}/ai-proposal-validation", produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditedRequestHandoff(Route.AI_PROPOSAL_VALIDATION)
    public ResponseEntity<?> validate(@PathVariable String workflowId, HttpServletRequest request) {
        // Handler audit is completed before this method. Source-store checks independently
        // re-read the exact OAuth session/account, tenant membership and current DRAFT.
        if (auth.getMode() != AuthMode.OAUTH || AuthContext.currentUserIdOrNull() == null
                || AuthContext.isPlatformAdmin() || AuthContext.getSessionId() == null
                || OrganizationContext.getOrganizationId() == null) return denied();

        if (workflowId == null || !workflowId.matches("[A-Za-z0-9_-]{1,128}")
                || !request.getRequestURI().equals(request.getContextPath() + "/workflows/"
                        + workflowId + "/ai-proposal-validation")) return denied();
        Integer draftVersion = draftVersion(request);
        if (draftVersion == null) return denied();
        if (!plainJson(request)) return response(415, new Message("Use an uncompressed UTF-8 JSON proposal."));
        if (request.getContentLengthLong() > MAX_BYTES) return tooLarge();

        byte[] body = null;
        try {
            // The strict parser receives the original bounded bytes, not a deserialized
            // object which may have erased duplicate keys or changed numeric types.
            body = request.getInputStream().readNBytes(MAX_BYTES + 1);
            if (body.length > MAX_BYTES) return tooLarge();
            AiProposalValidationStore.Result result = service.validate(workflowId, draftVersion, body);
            if (result instanceof AiProposalValidationStore.Validated valid) return response(200, valid.projection());
            if (result == AiProposalValidationStore.Invalid.INSTANCE)
                return response(422, new Message("The supplied proposal does not match the supported review schema."));
            return denied();
        } catch (IOException unavailable) {
            return response(400, new Message("The proposal could not be read."));
        } catch (RuntimeException unavailable) {
            return denied();
        } finally {
            if (body != null) Arrays.fill(body, (byte) 0);
        }
    }

    private static Integer draftVersion(HttpServletRequest request) {
        try {
            if (!request.getParameterMap().keySet().equals(Set.of("draftVersion"))) return null;
            String[] values = request.getParameterValues("draftVersion");
            if (values == null || values.length != 1 || values[0] == null
                    || !values[0].matches("[1-9][0-9]{0,9}")) return null;
            return Integer.valueOf(values[0]);
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private static boolean plainJson(HttpServletRequest request) {
        try {
            if (request.getHeader("Content-Encoding") != null) return false;
            var headers = request.getHeaders("Content-Type");
            if (headers == null || !headers.hasMoreElements()) return false;
            var media = MediaType.parseMediaType(headers.nextElement());
            return !headers.hasMoreElements() && MediaType.APPLICATION_JSON.getType().equals(media.getType())
                    && MediaType.APPLICATION_JSON.getSubtype().equals(media.getSubtype())
                    && (media.getCharset() == null || StandardCharsets.UTF_8.equals(media.getCharset()))
                    && media.getParameters().keySet().stream().allMatch("charset"::equalsIgnoreCase);
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static ResponseEntity<?> denied() {
        return response(404, new Message("Proposal validation unavailable for this saved draft."));
    }

    private static ResponseEntity<?> tooLarge() {
        return response(413, new Message("The proposal exceeds 8192 bytes."));
    }

    private static ResponseEntity<?> response(int status, Object body) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore()).header("X-Content-Type-Options", "nosniff").body(body);
    }

    public record Message(String message) {}
}
