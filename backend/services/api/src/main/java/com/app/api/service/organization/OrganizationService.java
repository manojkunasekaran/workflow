package com.app.api.service.organization;

import com.app.api.dto.CreateOrganizationRequest;
import com.app.api.dto.OrganizationResponse;
import com.app.api.dto.UpdateOrganizationRequest;
import com.app.api.service.WorkflowSourceWriteGuard;
import com.app.common.entity.Organization;
import com.app.common.exception.ResourceNotFoundException;
import com.app.common.exception.ValidationException;
import com.app.persistence.repository.OrganizationMembershipRepository;
import com.app.persistence.repository.OrganizationRepository;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class OrganizationService {

    private final OrganizationRepository organizationRepository;
    private final OrganizationMembershipRepository membershipRepository;
    private final WorkflowDefinitionRepository workflowDefinitionRepository;
    private final WorkflowSourceWriteGuard sourceWriteGuard;

    public OrganizationResponse createOrganization(CreateOrganizationRequest request) {
        sourceWriteGuard.requireLegacyWrites();
        if (request.getName() == null || request.getName().isBlank()) {
            throw new ValidationException("Organization name is required.");
        }
        Organization org = new Organization();
        org.setId(UUID.randomUUID().toString());
        org.setName(request.getName().trim());
        org.setSettings(new HashMap<>());
        org.setSettingsRevision(0L);
        org.setCreatedAt(Instant.now());
        org.setUpdatedAt(Instant.now());
        Organization saved = organizationRepository.save(org);
        return toResponse(saved);
    }

    public List<OrganizationResponse> listOrganizations() {
        return organizationRepository.findAll().stream()
                .map(this::toResponse)
                .toList();
    }

    public OrganizationResponse getOrganization(String id) {
        Organization org = organizationRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Organization", id));
        return toResponse(org);
    }

    public OrganizationResponse updateOrganization(String id, UpdateOrganizationRequest request) {
        sourceWriteGuard.requireLegacyWrites();
        if (request.getSettings() != null) {
            throw new ValidationException("Use the dedicated organization settings APIs.");
        }
        if (request.getName() == null || request.getName().isBlank()) {
            throw new ValidationException("Organization name is required.");
        }
        // Target only the display name so a stale admin read cannot restore
        // old security policy or credentials in the settings map.
        organizationRepository.updateDisplayName(id, request.getName().trim(), Instant.now());
        Organization current = organizationRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Organization", id));
        return toResponse(current);
    }

    public void deleteOrganization(String id) {
        sourceWriteGuard.requireLegacyWrites();
        Organization org = organizationRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Organization", id));

        long totalOrgs = organizationRepository.count();
        if (totalOrgs <= 1) {
            throw new ValidationException("Cannot delete the only remaining organization on the platform.");
        }

        long workflowCount = workflowDefinitionRepository.countByOrganizationId(id);
        if (workflowCount > 0) {
            throw new ValidationException("Cannot delete organization with " + workflowCount + " active workflows. Delete all workflows first.");
        }

        membershipRepository.deleteByOrganizationId(id);
        organizationRepository.deleteById(id);
    }

    private OrganizationResponse toResponse(Organization org) {
        long memberCount = membershipRepository.countByOrganizationId(org.getId());
        long workflowCount = workflowDefinitionRepository.countByOrganizationId(org.getId());

        return OrganizationResponse.builder()
                .id(org.getId())
                .name(org.getName())
                .memberCount(memberCount)
                .workflowCount(workflowCount)
                .createdAt(org.getCreatedAt())
                .build();
    }
}
