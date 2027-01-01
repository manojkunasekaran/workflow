package com.app.api.controller;

import com.app.api.dto.InviteMemberRequest;
import com.app.api.dto.OrgMemberResponse;
import com.app.api.dto.UpdateMemberRoleRequest;
import com.app.api.service.organization.OrganizationAdminAccess;
import com.app.api.service.organization.OrganizationMemberService;
import com.app.api.service.organization.GuardedMembershipMutationService;
import com.app.api.config.properties.WorkflowApiProperties;
import com.app.common.auth.OrganizationRole;
import com.app.persistence.admission.GuardedOrganizationMembershipWriter;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Manages members within the caller's active organization.
 *
 * <p>All mutation operations (add, update role, remove) are restricted to organization
 * administrators. Listing members is also restricted to org admins for privacy.
 *
 * <p>Authentication and organization context are established upstream by
 * {@code SessionOrganizationContextFilter}.
 */
@RestController
@RequestMapping("/organizations/members")
@RequiredArgsConstructor
public class OrganizationMemberController {

    private final OrganizationMemberService memberService;
    private final OrganizationAdminAccess orgAdminAccess;
    private final WorkflowApiProperties workflow;
    private final GuardedMembershipMutationService guarded;

    /**
     * Lists all members of the active organization.
     * Restricted to organization admins and platform admins.
     */
    @GetMapping
    public List<OrgMemberResponse> listMembers() {
        orgAdminAccess.requireOrgAdmin();
        return memberService.listMembers();
    }

    /**
     * Adds an existing user to the active organization.
     * Restricted to organization admins and platform admins.
     */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public OrgMemberResponse addMember(@RequestBody InviteMemberRequest request) {
        orgAdminAccess.requireOrgAdmin();
        return memberService.addMember(request);
    }

    /**
     * Updates the role of an existing member.
     * Restricted to organization admins and platform admins.
     */
    @PutMapping(value = "/{membershipId}/role", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> updateMemberRole(
            @PathVariable String membershipId,
            @RequestBody UpdateMemberRoleRequest request, HttpServletRequest servletRequest) {
        orgAdminAccess.requireOrgAdmin();
        if (workflow.legacySourceWritesAvailable()) {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON)
                    .body(memberService.updateMemberRole(membershipId, request.getRole()));
        }
        return response(guarded.changeRole(servletRequest, membershipId, request.getExpectedRole(), request.getRole()),
                "ROLE_CHANGE");
    }

    /**
     * Removes a member from the active organization.
     * Restricted to organization admins and platform admins.
     */
    @DeleteMapping("/{membershipId}")
    public ResponseEntity<?> removeMember(@PathVariable String membershipId,
                                          @RequestParam(required = false) OrganizationRole expectedRole,
                                          HttpServletRequest servletRequest) {
        orgAdminAccess.requireOrgAdmin();
        if (workflow.legacySourceWritesAvailable()) {
            memberService.removeMember(membershipId);
            return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        }
        return response(guarded.revoke(servletRequest, membershipId, expectedRole), "REVOKE");
    }

    public record MutationReceipt(String operation, String acknowledgement, String eventId) {}

    private static ResponseEntity<?> response(GuardedOrganizationMembershipWriter.Result result, String operation) {
        if (result == null || result.status() == null) return unavailable();
        return switch (result.status()) {
            case ACCEPTED, REPLAYED -> canonicalUuid(result.eventId())
                    ? ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON)
                        .body(new MutationReceipt(operation, result.status().name(), result.eventId()))
                    : unavailable();
            case DENIED -> reject(HttpStatus.NOT_FOUND, "Membership unavailable.");
            case CONFLICT -> reject(HttpStatus.CONFLICT, "Membership role has changed. Refresh before retrying.");
            case UNAVAILABLE -> unavailable();
            case RECONCILIATION_REQUIRED -> reject(HttpStatus.SERVICE_UNAVAILABLE,
                    "Membership change not confirmed. Refresh and reconcile before retrying.");
        };
    }

    private static boolean canonicalUuid(String value) {
        if (value == null || value.length() != 36) return false;
        try { return UUID.fromString(value).toString().equals(value); }
        catch (IllegalArgumentException invalid) { return false; }
    }

    private static ResponseEntity<Map<String, String>> unavailable() {
        return reject(HttpStatus.SERVICE_UNAVAILABLE, "Organization member changes are unavailable.");
    }

    private static ResponseEntity<Map<String, String>> reject(HttpStatus status, String message) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("message", message));
    }
}
