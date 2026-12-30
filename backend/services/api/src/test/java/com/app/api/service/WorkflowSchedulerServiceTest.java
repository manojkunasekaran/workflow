package com.app.api.service;

import com.app.api.config.properties.WorkflowApiProperties;
import com.app.api.schedule.PollScheduleNormalizer;
import com.app.api.schedule.TriggerScheduleRegistrar;
import com.app.api.service.poll.PollExecutionService;
import com.app.api.service.poll.TriggerRegistrationService;
import com.app.common.constant.ExecutionType;
import com.app.common.entity.WorkflowDefinition;
import com.app.common.entity.WorkflowVersion;
import com.app.common.enums.WorkflowStatus;
import com.app.common.enums.WorkflowVersionSnapshotType;
import com.app.common.model.trigger.PollConfig;
import com.app.common.model.trigger.PollHttpConfig;
import com.app.common.model.trigger.PollScheduleConfig;
import com.app.common.model.trigger.PollScheduleMode;
import com.app.common.model.trigger.ScheduleConfig;
import com.app.common.model.trigger.TriggerConfig;
import com.app.common.model.trigger.TriggerType;
import com.app.persistence.repository.WorkflowDefinitionRepository;
import com.app.persistence.repository.WorkflowVersionRepository;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import net.javacrumbs.shedlock.core.LockingTaskExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WorkflowSchedulerServiceTest {

    @Mock
    private WorkflowDefinitionRepository definitionRepository;

    @Mock
    private WorkflowVersionRepository versionRepository;

    @Mock
    private WorkflowExecutionService executionService;

    @Mock
    private LockingTaskExecutor lockingTaskExecutor;

    @Mock
    private TriggerRegistrationService triggerRegistrationService;

    @Mock
    private PollExecutionService pollExecutionService;

    private WorkflowSchedulerService schedulerService;

    @BeforeEach
    void setUp() {
        schedulerService = new WorkflowSchedulerService(
                definitionRepository,
                versionRepository,
                new WorkflowVersionSnapshotMapper(),
                executionService,
                lockingTaskExecutor,
                new WorkflowApiProperties(),
                new TriggerScheduleRegistrar(),
                new PollScheduleNormalizer(),
                triggerRegistrationService,
                pollExecutionService);
    }

    @Test
    void testLoadSchedules_RegistersPublishedAndLegacyActiveSchedulesOnly() {
        WorkflowDefinition wfPublished = new WorkflowDefinition();
        wfPublished.setId("wf-1");
        wfPublished.setOrganizationId("org-1");
        wfPublished.setStatus(WorkflowStatus.PUBLISHED);
        wfPublished.setPublishedVersion(2);

        WorkflowVersion v2 = WorkflowVersion.builder()
                .workflowDefinitionId("wf-1")
                .organizationId("org-1")
                .version(2)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .trigger(TriggerConfig.builder()
                        .type(TriggerType.SCHEDULE)
                        .schedule(ScheduleConfig.builder().active(true).cronExpression("0 */5 * * * *").build())
                        .build())
                .build();
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-1", "wf-1", 2))
                .thenReturn(Optional.of(v2));

        WorkflowDefinition wfDraft = new WorkflowDefinition();
        wfDraft.setId("wf-draft");
        wfDraft.setOrganizationId("org-1");
        wfDraft.setStatus(WorkflowStatus.DRAFT);
        wfDraft.setTrigger(TriggerConfig.builder()
                .type(TriggerType.SCHEDULE)
                .schedule(ScheduleConfig.builder().active(true).cronExpression("0 */5 * * * *").build())
                .build());

        WorkflowDefinition wfLegacyInactive = new WorkflowDefinition();
        wfLegacyInactive.setId("wf-2");
        wfLegacyInactive.setTrigger(TriggerConfig.builder()
                .type(TriggerType.SCHEDULE)
                .schedule(ScheduleConfig.builder().active(false).cronExpression("0 */15 * * * *").build())
                .build());

        when(definitionRepository.findAll()).thenReturn(List.of(wfPublished, wfDraft, wfLegacyInactive));

        schedulerService.loadSchedules();

        assertTrue(schedulerService.hasActiveSchedule("wf-1"));
        assertFalse(schedulerService.hasActiveSchedule("wf-draft"));
        assertFalse(schedulerService.hasActiveSchedule("wf-2"));
    }

    @Test
    void testSyncSchedule_RegistersNewSchedule() {
        WorkflowDefinition wf = new WorkflowDefinition();
        wf.setId("wf-3");
        wf.setTrigger(TriggerConfig.builder()
                .type(TriggerType.SCHEDULE)
                .schedule(ScheduleConfig.builder().active(true).cronExpression("0 0 * * * *").build())
                .build());

        assertFalse(schedulerService.hasActiveSchedule("wf-3"));

        schedulerService.syncSchedule(wf);

        assertTrue(schedulerService.hasActiveSchedule("wf-3"));
    }

    @Test
    void testSyncSchedule_CancelsExistingScheduleWhenDisabled() {
        WorkflowDefinition wf = new WorkflowDefinition();
        wf.setId("wf-4");
        wf.setTrigger(TriggerConfig.builder()
                .type(TriggerType.SCHEDULE)
                .schedule(ScheduleConfig.builder().active(true).cronExpression("0 0 * * * *").build())
                .build());

        schedulerService.syncSchedule(wf);
        assertTrue(schedulerService.hasActiveSchedule("wf-4"));

        wf.getTrigger().getSchedule().setActive(false);
        schedulerService.syncSchedule(wf);

        assertFalse(schedulerService.hasActiveSchedule("wf-4"));
    }

    @Test
    void testSyncPollTrigger_RegistersCronPoll() {
        WorkflowDefinition wf = buildPollWorkflow("poll-1", 300L);
        assertFalse(schedulerService.hasActivePollTrigger("poll-1"));

        schedulerService.syncPollTrigger(wf);

        assertTrue(schedulerService.hasActivePollTrigger("poll-1"));
        verify(triggerRegistrationService).upsertOnSync(wf);
    }

    @Test
    void testSyncPollTrigger_RegistersFixedRateForSubMinuteInterval() {
        WorkflowDefinition wf = buildPollWorkflow("poll-2", 90L);
        schedulerService.syncPollTrigger(wf);

        assertTrue(schedulerService.hasActivePollTrigger("poll-2"));
    }

    @Test
    void testSyncPollTrigger_CancelsWhenDisabled() {
        WorkflowDefinition wf = buildPollWorkflow("poll-3", 300L);
        schedulerService.syncPollTrigger(wf);
        assertTrue(schedulerService.hasActivePollTrigger("poll-3"));

        wf.getTrigger().getPoll().setActive(false);
        schedulerService.syncPollTrigger(wf);

        assertFalse(schedulerService.hasActivePollTrigger("poll-3"));
        verify(triggerRegistrationService).deactivate("poll-3");
    }

    @Test
    void testLoadSchedules_RegistersActivePollTriggers() {
        WorkflowDefinition wf = buildPollWorkflow("poll-4", 300L);
        when(definitionRepository.findAll()).thenReturn(List.of(wf));

        schedulerService.loadSchedules();

        assertTrue(schedulerService.hasActivePollTrigger("poll-4"));
    }

    private WorkflowDefinition buildPollWorkflow(String id, long intervalSeconds) {
        WorkflowDefinition wf = new WorkflowDefinition();
        wf.setId(id);
        wf.setTrigger(TriggerConfig.builder()
                .type(TriggerType.POLL)
                .poll(PollConfig.builder()
                        .active(true)
                        .schedule(PollScheduleConfig.builder()
                                .mode(PollScheduleMode.FIXED_INTERVAL)
                                .intervalSeconds(intervalSeconds)
                                .build())
                        .http(PollHttpConfig.builder()
                                .url("https://api.example.com/items")
                                .method("GET")
                                .build())
                        .build())
                .build());
        return wf;
    }

    @Test
    void testTriggerWorkflow_ExecutesPublishedVersionForOrganization() {
        WorkflowDefinition wf = new WorkflowDefinition();
        wf.setId("wf-sched-1");
        wf.setOrganizationId("org-sched-1");
        wf.setStatus(WorkflowStatus.PUBLISHED);
        wf.setPublishedVersion(3);

        WorkflowVersion v3 = WorkflowVersion.builder()
                .workflowDefinitionId("wf-sched-1")
                .organizationId("org-sched-1")
                .version(3)
                .snapshotType(WorkflowVersionSnapshotType.PUBLISHED)
                .build();

        when(definitionRepository.findById("wf-sched-1")).thenReturn(Optional.of(wf));
        when(versionRepository.findByOrganizationIdAndWorkflowDefinitionIdAndVersion("org-sched-1", "wf-sched-1", 3))
                .thenReturn(Optional.of(v3));
        doAnswer(inv -> {
            Runnable r = inv.getArgument(0);
            r.run();
            return null;
        }).when(lockingTaskExecutor).executeWithLock(any(Runnable.class), any());

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                schedulerService, "triggerWorkflow", "wf-sched-1");

        verify(executionService).triggerExecutionForOrganization(
                "wf-sched-1", "org-sched-1", null, ExecutionType.ASYNC, TriggerType.SCHEDULE, 3);
    }

    @Test
    void testTriggerWorkflow_skipsDraftWorkflow() {
        WorkflowDefinition draft = new WorkflowDefinition();
        draft.setId("wf-draft");
        draft.setOrganizationId("org-sched-1");
        draft.setStatus(WorkflowStatus.DRAFT);

        when(definitionRepository.findById("wf-draft")).thenReturn(Optional.of(draft));

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                schedulerService, "triggerWorkflow", "wf-draft");

        verify(executionService, never()).triggerExecutionForOrganization(any(), any(), any(), any(), any(), any());
    }
}
