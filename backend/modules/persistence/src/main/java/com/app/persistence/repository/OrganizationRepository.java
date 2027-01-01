package com.app.persistence.repository;

import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.data.mongodb.repository.Query;
import org.springframework.data.mongodb.repository.Update;
import com.app.common.model.settings.OrgAppearanceSettings;
import com.app.common.model.settings.OrgWebhookSettings;
import com.app.common.model.settings.McpSettings;
import com.app.common.model.settings.UserAppearanceSettings;
import java.time.Instant;
import org.springframework.stereotype.Repository;

import com.app.common.entity.Organization;

@Repository
public interface OrganizationRepository extends MongoRepository<Organization, String> {

    /** Never replace the full organization document for a display-name edit. */
    @Query("{ '_id': ?0 }")
    @Update("{ '$set': { 'name': ?1, 'updatedAt': ?2 } }")
    long updateDisplayName(String id, String name, Instant updatedAt);

    // Typed namespace-only settings CAS. Null matches missing/null legacy revision.
    // No arbitrary caller-controlled settings path or whole document overwrite.
    @Query("{ '_id': ?0, 'settingsRevision': ?1 }")
    @Update("{ '$set': { 'settings.webhooks': ?2, 'settingsRevision': ?3, 'updatedAt': ?4 } }")
    long compareAndSetWebhookSettings(String id, Long expectedRevision, OrgWebhookSettings settings,
                                     long nextRevision, Instant updatedAt);

    @Query("{ '_id': ?0, 'settingsRevision': ?1 }")
    @Update("{ '$set': { 'settings.appearance': ?2, 'settingsRevision': ?3, 'updatedAt': ?4 } }")
    long compareAndSetAppearanceSettings(String id, Long expectedRevision, OrgAppearanceSettings settings,
                                        long nextRevision, Instant updatedAt);

    @Query("{ '_id': ?0, 'settingsRevision': ?1 }")
    @Update("{ '$set': { 'settings.mcp': ?2, 'settingsRevision': ?3, 'updatedAt': ?4 } }")
    long compareAndSetMcpSettings(String id, Long expectedRevision, McpSettings settings,
                                 long nextRevision, Instant updatedAt);
    @Query("{ '_id': ?0, 'settingsRevision': ?1 }")
    @Update("{ '$set': { 'settings.userAppearance': ?2, 'settingsRevision': ?3, 'updatedAt': ?4 } }")
    long compareAndSetUserAppearanceSettings(String id, Long expectedRevision, UserAppearanceSettings settings,
                                            long nextRevision, Instant updatedAt);

    // Legacy null-parent settings: initialize only if the exact observed
    // parent is still absent/null and the source revision still matches.
    @Query("{ '_id': ?0, 'settingsRevision': ?1, 'settings': null }")
    @Update("{ '$set': { 'settings': { 'webhooks': ?2 }, 'settingsRevision': ?3, 'updatedAt': ?4 } }")
    long initializeWebhookSettings(String id, Long expectedRevision, OrgWebhookSettings settings,
                                   long nextRevision, Instant updatedAt);

    @Query("{ '_id': ?0, 'settingsRevision': ?1, 'settings': null }")
    @Update("{ '$set': { 'settings': { 'appearance': ?2 }, 'settingsRevision': ?3, 'updatedAt': ?4 } }")
    long initializeAppearanceSettings(String id, Long expectedRevision, OrgAppearanceSettings settings,
                                      long nextRevision, Instant updatedAt);

    @Query("{ '_id': ?0, 'settingsRevision': ?1, 'settings': null }")
    @Update("{ '$set': { 'settings': { 'mcp': ?2 }, 'settingsRevision': ?3, 'updatedAt': ?4 } }")
    long initializeMcpSettings(String id, Long expectedRevision, McpSettings settings,
                               long nextRevision, Instant updatedAt);

    @Query("{ '_id': ?0, 'settingsRevision': ?1, 'settings': null }")
    @Update("{ '$set': { 'settings': { 'userAppearance': ?2 }, 'settingsRevision': ?3, 'updatedAt': ?4 } }")
    long initializeUserAppearanceSettings(String id, Long expectedRevision, UserAppearanceSettings settings,
                                         long nextRevision, Instant updatedAt);
}
