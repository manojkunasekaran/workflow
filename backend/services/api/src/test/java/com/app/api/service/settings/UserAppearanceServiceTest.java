package com.app.api.service.settings;

import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.dto.UserAppearancePatchRequest;
import com.app.api.exception.WorkflowSourceWriterUnavailableException;
import com.app.api.service.WorkflowSourceWriteGuard;
import com.app.api.service.organization.OrganizationAccess;
import com.app.common.entity.Organization;
import com.app.common.exception.ValidationException;
import com.app.common.model.settings.UserAppearanceSettings;
import com.app.persistence.repository.OrganizationRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UserAppearanceServiceTest {

    private OrganizationRepository organizationRepository;
    private OrganizationAccess organizationAccess;
    private WorkflowApiProperties properties;
    private UserAppearanceService service;
    private Organization org;

    @BeforeEach
    void setUp() {
        organizationRepository = mock(OrganizationRepository.class);
        organizationAccess = mock(OrganizationAccess.class);
        properties = new WorkflowApiProperties();
        service = new UserAppearanceService(organizationRepository, organizationAccess, new ObjectMapper(),
                new WorkflowSourceWriteGuard(properties));
        org = new Organization();
        org.setId("org-1");
        org.setName("Test");
        org.setSettings(new HashMap<>());
        when(organizationAccess.requireOrganization()).thenReturn(org);
    }

    @Test
    void getReturnsDefaultsEvenWhenMutationsAreUnavailable() {
        properties.setSourceWriterMode(WorkflowApiProperties.SourceWriterMode.DURABLE_REQUIRED);
        var response = service.getAppearance();
        assertThat(response.getThemeMode()).isEqualTo("system");
        assertThat(response.getAccentPresetId()).isEqualTo("default");
        verifyNoInteractions(organizationRepository);
    }

    @Test
    void patchUsesOnlyTypedNamespaceCasAndKeepsObservedSettingsUnchanged() {
        org.setSettingsRevision(7L);
        org.getSettings().put("userAppearance", Map.of("themeMode", "light",
                "accentPresetId", "teal", "density", "comfortable", "radiusPreset", "md"));
        org.getSettings().put("webhooks", Map.of("allowOpenWebhooks", false));
        var before = new HashMap<>(org.getSettings());
        when(organizationRepository.compareAndSetUserAppearanceSettings(eq("org-1"), eq(7L),
                any(UserAppearanceSettings.class), eq(8L), any(Instant.class))).thenReturn(1L);

        var response = service.patchAppearance(patch());

        assertThat(response.getThemeMode()).isEqualTo("dark");
        assertThat(response.getDensity()).isEqualTo("compact");
        assertThat(response.getAccentPresetId()).isEqualTo("teal");
        var written = ArgumentCaptor.forClass(UserAppearanceSettings.class);
        verify(organizationRepository).compareAndSetUserAppearanceSettings(eq("org-1"), eq(7L),
                written.capture(), eq(8L), any(Instant.class));
        assertThat(written.getValue().getAccentPresetId()).isEqualTo("teal");
        assertThat(written.getValue().getThemeMode()).isEqualTo("dark");
        assertThat(org.getSettings()).isEqualTo(before);
        assertThat(org.getSettingsRevision()).isEqualTo(7L);
        verify(organizationAccess).requireOrganization();
        verifyNoMoreInteractions(organizationRepository);
    }

    @Test
    void existingSettingsWithNullLegacyRevisionUseNamespaceCas() {
        when(organizationRepository.compareAndSetUserAppearanceSettings(eq("org-1"), isNull(),
                any(UserAppearanceSettings.class), eq(1L), any(Instant.class))).thenReturn(1L);
        assertThat(service.patchAppearance(patch()).getThemeMode()).isEqualTo("dark");
        verify(organizationRepository).compareAndSetUserAppearanceSettings(eq("org-1"), isNull(),
                any(UserAppearanceSettings.class), eq(1L), any(Instant.class));
        verifyNoMoreInteractions(organizationRepository);
    }

    @Test
    void nullParentAndNullRevisionUseOnlyConditionalInitialization() {
        org.setSettings(null);
        when(organizationRepository.initializeUserAppearanceSettings(eq("org-1"), isNull(),
                any(UserAppearanceSettings.class), eq(1L), any(Instant.class))).thenReturn(1L);
        assertThat(service.patchAppearance(patch()).getDensity()).isEqualTo("compact");
        verify(organizationRepository).initializeUserAppearanceSettings(eq("org-1"), isNull(),
                any(UserAppearanceSettings.class), eq(1L), any(Instant.class));
        assertThat(org.getSettings()).isNull();
        verifyNoMoreInteractions(organizationRepository);
    }

    @Test
    void staleRevisionRejectsWithoutFallbackOrFullDocumentSave() {
        org.setSettingsRevision(7L);
        assertThrows(ValidationException.class, () -> service.patchAppearance(patch()));
        verify(organizationRepository).compareAndSetUserAppearanceSettings(eq("org-1"), eq(7L),
                any(UserAppearanceSettings.class), eq(8L), any(Instant.class));
        verifyNoMoreInteractions(organizationRepository);
    }

    @Test
    void racedInitializationRejectsWithoutFallback() {
        org.setSettings(null);
        assertThrows(ValidationException.class, () -> service.patchAppearance(patch()));
        verify(organizationRepository).initializeUserAppearanceSettings(eq("org-1"), isNull(),
                any(UserAppearanceSettings.class), eq(1L), any(Instant.class));
        verifyNoMoreInteractions(organizationRepository);
    }

    @Test
    void durableRequiredDeniesBeforeAnyOrganizationLookupOrMutation() {
        properties.setSourceWriterMode(WorkflowApiProperties.SourceWriterMode.DURABLE_REQUIRED);
        assertThrows(WorkflowSourceWriterUnavailableException.class, () -> service.patchAppearance(patch()));
        verifyNoInteractions(organizationAccess, organizationRepository);
    }

    @Test
    void exhaustedRevisionDeniesWithoutRepositoryMutation() {
        org.setSettingsRevision(Long.MAX_VALUE);
        assertThrows(WorkflowSourceWriterUnavailableException.class, () -> service.patchAppearance(patch()));
        verifyNoInteractions(organizationRepository);
    }

    private static UserAppearancePatchRequest patch() {
        UserAppearancePatchRequest request = new UserAppearancePatchRequest();
        request.setThemeMode("dark");
        request.setDensity("compact");
        return request;
    }
}
