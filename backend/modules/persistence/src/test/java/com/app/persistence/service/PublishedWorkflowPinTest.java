package com.app.persistence.service;

import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowVersionSnapshotType;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PublishedWorkflowPinTest {
    @Test
    void runtimePinRequiresExactPositiveOwnedPublishedTuple() {
        WorkflowVersion publication = WorkflowVersion.builder()
                .organizationId("org-a").workflowDefinitionId("wf-a").version(2)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED).build();

        assertThat(WorkflowVersionSnapshotMapper.matchesPublishedPin(publication, "org-a", "wf-a", 2)).isTrue();
        assertThat(WorkflowVersionSnapshotMapper.matchesPublishedPin(publication, "org-b", "wf-a", 2)).isFalse();
        assertThat(WorkflowVersionSnapshotMapper.matchesPublishedPin(publication, "org-a", "wf-b", 2)).isFalse();
        assertThat(WorkflowVersionSnapshotMapper.matchesPublishedPin(publication, "org-a", "wf-a", 3)).isFalse();
        assertThat(WorkflowVersionSnapshotMapper.matchesPublishedPin(publication, " ", "wf-a", 2)).isFalse();
        assertThat(WorkflowVersionSnapshotMapper.matchesPublishedPin(publication, null, "wf-a", 2)).isFalse();
        assertThat(WorkflowVersionSnapshotMapper.matchesPublishedPin(publication, "org-a", "", 2)).isFalse();
        assertThat(WorkflowVersionSnapshotMapper.matchesPublishedPin(publication, "org-a", "wf-a", null)).isFalse();
        assertThat(WorkflowVersionSnapshotMapper.matchesPublishedPin(publication, "org-a", "wf-a", 0)).isFalse();
        assertThat(WorkflowVersionSnapshotMapper.matchesPublishedPin(null, "org-a", "wf-a", 2)).isFalse();

        publication.setSnapshotType(WorkflowVersionSnapshotType.PRE_RESTORE_BACKUP);
        assertThat(WorkflowVersionSnapshotMapper.matchesPublishedPin(publication, "org-a", "wf-a", 2)).isFalse();
        publication.setSnapshotType(null);
        assertThat(WorkflowVersionSnapshotMapper.matchesPublishedPin(publication, "org-a", "wf-a", 2)).isFalse();
    }
}
