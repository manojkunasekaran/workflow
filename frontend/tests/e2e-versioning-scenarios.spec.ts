// Should read the rules before creating/updating the test files
import { test, expect } from '@playwright/test';
import {
    TEST_IDS,
    buildAuditLog,
    buildExecution,
    buildFormTrigger,
    buildHttpTask,
    buildVersionDetail,
    buildWorkflow,
    isLiveBackendMode,
    setupVersioningSimulation,
    type VersioningSimulatorState,
} from './e2e-versioning-helpers';

let simState: VersioningSimulatorState;

test.describe('Cross-Feature Pairwise (Tier 3) & Full Multi-Page Scenarios (Tier 4)', () => {
    test.beforeEach(async ({ page }) => {
        simState = await setupVersioningSimulation(page, {
            workflows: [buildWorkflow()],
        });
    });

    test.describe('Tier 3 — Pairwise Cross-Feature Scenarios', () => {
        test('[Scenario][Tier3][F1][F7][F12] Studio publish and subsequent draft save sync status, version, and unpublished badges on /workflows', async ({
            page,
        }) => {
            const wfId = simState.resolveWorkflowId('wf-1');
            await page.goto(`/workflows/${wfId}`);
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadge)).toHaveText('Draft');

            await page.getByTestId(TEST_IDS.publishWorkflowBtn).click();
            await page.getByTestId(TEST_IDS.publishChangeNoteInput).fill('First live build');
            await page.getByTestId(TEST_IDS.publishConfirmBtn).click();
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadge)).toHaveText('Published v1');

            // Modify draft & save without publishing
            await page.getByTestId(TEST_IDS.workflowNameInput).fill('Order Processing v2 Draft');
            await page.getByTestId(TEST_IDS.saveWorkflowBtn).click();
            await expect(page.getByTestId(TEST_IDS.unpublishedChangesIndicator)).toBeVisible();

            // Navigate back to /workflows -> verify list reflects Published + v1 + unpublished indicator
            await page.getByTestId(TEST_IDS.backToWorkflowsBtn).click();
            await expect(page).toHaveURL('/workflows');
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadgeById(wfId))).toHaveText(
                'Published',
            );
            await expect(page.getByTestId(TEST_IDS.workflowVersionBadgeById(wfId))).toHaveText(
                'v1',
            );
            await expect(
                page.getByTestId(TEST_IDS.workflowUnpublishedIndicatorById(wfId)),
            ).toBeVisible();
        });

        test('[Scenario][Tier3][F3][F7][F11] Dirty draft restore creates PRE_RESTORE_BACKUP snapshot and keeps live version intact', async ({
            page,
        }) => {
            const v1 = buildVersionDetail('wf-1', 1, {
                name: 'Order Processing v1',
                changeNote: 'Stable v1',
            });
            const wfId = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    name: 'Order Processing Experimental',
                    status: 'PUBLISHED',
                    draftVersion: 2,
                    publishedVersion: 1,
                    hasUnpublishedChanges: true,
                }),
                [v1],
            );

            await page.goto(`/workflows/${wfId}`);
            await page.getByTestId(TEST_IDS.versionHistoryBtn).click();
            await page.getByTestId(TEST_IDS.restoreVersionBtn(1)).click();
            await expect(page.getByTestId(TEST_IDS.restoreModeDraft)).toHaveAttribute(
                'aria-checked',
                'true',
            );
            await page.getByTestId(TEST_IDS.restoreChangeNoteInput).fill('Revert experimental draft');
            await page.getByTestId(TEST_IDS.restoreConfirmBtn).click();

            await expect(page.getByTestId(TEST_IDS.workflowNameInput)).toHaveValue(
                'Order Processing v1',
            );
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadge)).toHaveText('Published v1');

            // Verify PRE_RESTORE_BACKUP v2 exists and can be toggled off via includeBackups
            await page.getByTestId(TEST_IDS.versionsRefreshBtn).click();
            await expect(page.getByTestId(TEST_IDS.versionRow(2))).toContainText('Backup');
            await page.getByTestId(TEST_IDS.versionsIncludeBackupsToggle).uncheck();
            await expect(page.getByTestId(TEST_IDS.versionRow(2))).not.toBeVisible();
            await expect(page.getByTestId(TEST_IDS.versionRow(1))).toBeVisible();
        });

        test('[Scenario][Tier3][F4][F6][F11] Studio draft save and publish mutations immediately populate Studio Audit Log tab', async ({
            page,
        }) => {
            const wfId = simState.resolveWorkflowId('wf-1');
            await page.goto(`/workflows/${wfId}`);

            await page.getByTestId(TEST_IDS.workflowNameInput).fill('Order Processing Renamed');
            await page.getByTestId(TEST_IDS.saveWorkflowBtn).click();
            await expect(page.getByTestId(TEST_IDS.studioStatusMessage)).toContainText('Workflow saved');

            await page.getByTestId(TEST_IDS.publishWorkflowBtn).click();
            await page.getByTestId(TEST_IDS.publishChangeNoteInput).fill('Publish renamed flow');
            await page.getByTestId(TEST_IDS.publishConfirmBtn).click();
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadge)).toHaveText('Published v1');

            await page.getByTestId(TEST_IDS.versionHistoryBtn).click();
            await page.getByTestId(TEST_IDS.historyTabAudits).click();

            await expect(page.getByTestId(TEST_IDS.versionHistoryDrawer)).not.toContainText(
                'No audit events found',
            );
            await page.getByTestId(TEST_IDS.drawerAuditActionFilter).selectOption('PUBLISHED');
            await expect(page.getByTestId(TEST_IDS.versionHistoryDrawer)).toContainText(
                'Publish renamed flow',
            );
        });

        test('[Scenario][Tier3][F5][F8][F13] Pinned execution of v1 preserves v1 graph after workflow advances to v2', async ({
            page,
        }) => {
            const trigger = buildFormTrigger();
            const v1 = buildVersionDetail('wf-1', 1, {
                name: 'Order Processing',
                tasks: [buildHttpTask('http_v1', 'Charge Card v1', 'https://pay-v1.example.com')],
                trigger,
            });
            const v2 = buildVersionDetail('wf-1', 2, {
                name: 'Order Processing',
                tasks: [
                    buildHttpTask('http_v2', 'Charge Card v2', 'https://pay-v2.example.com'),
                    buildHttpTask('http_ledger', 'Write Ledger', 'https://ledger.example.com'),
                ],
                taskCount: 2,
                trigger,
            });
            await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    name: 'Order Processing',
                    status: 'PUBLISHED',
                    draftVersion: 1,
                    publishedVersion: 1,
                    hasUnpublishedChanges: false,
                    tasks: v1.tasks,
                    trigger,
                }),
                [v1],
            );
            const execId = await simState.seedExecution(
                buildExecution({
                    id: 'exec-v1-live',
                    workflowId: 'wf-1',
                    workflowVersion: 1,
                    triggeredBy: 'WEBHOOK',
                }),
            );
            await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    name: 'Order Processing',
                    status: 'PUBLISHED',
                    draftVersion: 3,
                    publishedVersion: 2,
                    hasUnpublishedChanges: false,
                    tasks: v2.tasks,
                    trigger,
                }),
                [v2, v1],
            );

            await page.goto(`/executions/${execId}`);
            await expect(
                page.getByTestId(TEST_IDS.executionWorkflowVersionBadge),
            ).toContainText('v1');
            await expect(page.getByTestId(TEST_IDS.taskNode('http_v1'))).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.taskNode('http_v2'))).not.toBeVisible();
            await expect(page.getByTestId(TEST_IDS.taskNode('http_ledger'))).not.toBeVisible();
        });

        test('[Scenario][Tier3][F7][F11][F12] Unpublishing in Studio reverts /workflows badge to Draft and records UNPUBLISHED audit', async ({
            page,
        }) => {
            const v1 = buildVersionDetail('wf-1', 1);
            const wfId = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    name: 'Order Processing',
                    status: 'PUBLISHED',
                    publishedVersion: 1,
                    hasUnpublishedChanges: false,
                }),
                [v1],
            );

            await page.goto(`/workflows/${wfId}`);
            await page.getByTestId(TEST_IDS.studioMoreActionsBtn).click();
            await page.getByTestId(TEST_IDS.unpublishWorkflowMenuItem).click();
            await page.getByTestId(TEST_IDS.unpublishNoteInput).fill('Maintenance window');
            await page.getByTestId(TEST_IDS.unpublishConfirmBtn).click();
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadge)).toHaveText('Draft');

            await page.getByTestId(TEST_IDS.backToWorkflowsBtn).click();
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadgeById(wfId))).toHaveText(
                'Draft',
            );

            await page.getByTestId(TEST_IDS.navLinkAudits).click();
            await expect(page).toHaveURL('/audits');
            await page.getByTestId(TEST_IDS.auditsFilterAction).selectOption('UNPUBLISHED');
            await expect(page.getByTestId(TEST_IDS.auditsTableContainer)).toContainText(
                'Maintenance window',
            );
        });

        test('[Scenario][Tier3][F4][F6][F9] Deleted workflow audit log stays searchable on /audits by action DELETED', async ({
            page,
        }) => {
            await simState.seedAudits([
                buildAuditLog({
                    id: 'aud-del-1',
                    workflowDefinitionId: 'wf-gone',
                    workflowName: 'Decommissioned Sync',
                    action: 'DELETED',
                    actorEmail: 'ops@workflow.local',
                    summary: 'Deleted workflow Decommissioned Sync',
                    changes: [
                        {
                            field: 'deleted',
                            changeType: 'DELETED',
                            detail: 'Decommissioned Sync',
                        },
                    ],
                }),
                buildAuditLog({
                    id: 'aud-keep-1',
                    workflowDefinitionId: 'wf-1',
                    workflowName: 'Order Processing',
                    action: 'CREATED',
                    summary: 'Created Order Processing',
                }),
            ]);

            const delId = isLiveBackendMode()
                ? await simState.resolveLatestAuditId('wf-gone', 'DELETED')
                : simState.resolveAuditId('aud-del-1');
            const keepId = isLiveBackendMode()
                ? await simState.resolveLatestAuditId('wf-1', 'CREATED')
                : simState.resolveAuditId('aud-keep-1');

            await page.goto('/audits');
            await page.getByTestId(TEST_IDS.auditsFilterAction).selectOption('DELETED');

            await expect(page.getByTestId(TEST_IDS.auditRow(delId))).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.auditRow(keepId))).not.toBeVisible();
            await page.getByTestId(TEST_IDS.auditDiffToggle(delId)).click();
            await expect(page.getByTestId(TEST_IDS.auditDiffPanel(delId))).toContainText(
                'Decommissioned Sync',
            );
        });
    });

    test.describe('Tier 4 — Full Multi-Page End-to-End Journeys', () => {
        test('[Scenario][Tier4][F1][F3][F4][F7][F11][F12] Full authoring lifecycle across Studio, Workflows List, and Org Audits', async ({
            page,
        }) => {
            const wfId = simState.resolveWorkflowId('wf-1');
            await page.goto(`/workflows/${wfId}`);
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadge)).toHaveText('Draft');

            await page.getByTestId(TEST_IDS.workflowNameInput).fill('Invoice Fulfillment');
            await page.getByTestId(TEST_IDS.saveWorkflowBtn).click();
            await expect(page.getByTestId(TEST_IDS.studioStatusMessage)).toContainText(
                'Workflow saved',
            );

            // Publish v1
            await page.getByTestId(TEST_IDS.publishWorkflowBtn).click();
            await page.getByTestId(TEST_IDS.publishChangeNoteInput).fill('Release v1');
            await page.getByTestId(TEST_IDS.publishConfirmBtn).click();
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadge)).toHaveText('Published v1');

            // Edit draft -> save -> quick-publish v2 from banner
            await page.getByTestId(TEST_IDS.workflowNameInput).fill('Invoice Fulfillment v2');
            await page.getByTestId(TEST_IDS.saveWorkflowBtn).click();
            await page.getByTestId(TEST_IDS.bannerPublishBtn).click();
            await page.getByTestId(TEST_IDS.publishChangeNoteInput).fill('Release v2');
            await page.getByTestId(TEST_IDS.publishConfirmBtn).click();
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadge)).toHaveText('Published v2');

            // Verify Workflow List shows Published v2 clean
            await page.getByTestId(TEST_IDS.backToWorkflowsBtn).click();
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadgeById(wfId))).toHaveText(
                'Published',
            );
            await expect(page.getByTestId(TEST_IDS.workflowVersionBadgeById(wfId))).toHaveText(
                'v2',
            );
            await expect(
                page.getByTestId(TEST_IDS.workflowUnpublishedIndicatorById(wfId)),
            ).not.toBeVisible();

            // Verify Org Audits recorded DRAFT_UPDATED and both PUBLISHED events
            await page.getByTestId(TEST_IDS.navLinkAudits).click();
            await expect(page).toHaveURL('/audits');
            await page.getByTestId(TEST_IDS.auditsFilterWorkflow).selectOption(wfId);
            await page.getByTestId(TEST_IDS.auditsFilterAction).selectOption('PUBLISHED');
            await expect(page.getByTestId(TEST_IDS.auditsTableContainer)).toContainText('Release v2');
            await expect(page.getByTestId(TEST_IDS.auditsTableContainer)).toContainText('Release v1');
        });

        test('[Scenario][Tier4][F3][F5][F7][F11][F13] Production incident rollback: restore v1 & publish v3, verify draft run vs pinned v3 & v2 executions', async ({
            page,
        }) => {
            const trigger = buildFormTrigger();
            const v1 = buildVersionDetail('wf-1', 1, {
                name: 'Order Processing Stable',
                tasks: [buildHttpTask('http_stable', 'Stable Endpoint', 'https://stable.example.com')],
                changeNote: 'Known good v1',
                trigger,
            });
            const v2 = buildVersionDetail('wf-1', 2, {
                name: 'Order Processing Regression',
                tasks: [buildHttpTask('http_buggy', 'Buggy Endpoint', 'https://buggy.example.com')],
                changeNote: 'Bad v2 deploy',
                trigger,
            });
            const wfId = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    name: 'Order Processing Regression',
                    status: 'PUBLISHED',
                    draftVersion: 2,
                    publishedVersion: 2,
                    hasUnpublishedChanges: false,
                    tasks: v2.tasks,
                    trigger,
                }),
                [v2, v1],
            );
            const execV2Id = await simState.seedExecution(
                buildExecution({
                    id: 'exec-v2-fail',
                    workflowId: 'wf-1',
                    workflowVersion: 2,
                    status: 'FAILED',
                    triggeredBy: 'FORM',
                    startTime: '2026-12-24T11:30:00Z',
                }),
            );

            // Rollback in Studio: Restore v1 & Publish immediately -> creates v3
            await page.goto(`/workflows/${wfId}`);
            await page.getByTestId(TEST_IDS.versionHistoryBtn).click();
            await page.getByTestId(TEST_IDS.restoreVersionBtn(1)).click();
            await page.getByTestId(TEST_IDS.restoreModePublish).click();
            await page.getByTestId(TEST_IDS.restoreChangeNoteInput).fill('Emergency rollback to v1');
            await page.getByTestId(TEST_IDS.restoreConfirmBtn).click();

            await expect(page.getByTestId(TEST_IDS.workflowStatusBadge)).toHaveText('Published v3');
            await expect(page.getByTestId(TEST_IDS.taskNode('http_stable'))).toBeVisible();

            // Manual Studio Run executes Draft (workflowVersion: null, no pinned version badge)
            await page.getByTestId(TEST_IDS.runWorkflowBtn).click();
            await expect(page.getByTestId(TEST_IDS.viewExecutionLink)).toBeVisible();
            await page.getByTestId(TEST_IDS.viewExecutionLink).click();
            await expect(page).toHaveURL(/\/executions\/[^/]+/);
            await expect(
                page.getByTestId(TEST_IDS.executionWorkflowVersionBadge),
            ).not.toBeVisible();
            await expect(page.getByTestId(TEST_IDS.taskNode('http_stable'))).toBeVisible();

            // Live-triggered v3 execution pins v3 and executes restored v1 graph
            const execV3Id = await simState.seedExecution(
                buildExecution({
                    id: 'exec-v3-live',
                    workflowId: 'wf-1',
                    workflowVersion: 3,
                    triggeredBy: 'FORM',
                    startTime: '2026-12-24T12:15:00Z',
                }),
            );
            await page.goto(`/executions/${execV3Id}`);
            await expect(
                page.getByTestId(TEST_IDS.executionWorkflowVersionBadge),
            ).toContainText('v3');
            await expect(page.getByTestId(TEST_IDS.taskNode('http_stable'))).toBeVisible();

            // Historical failed execution still loads v2 graph
            await page.getByTestId(TEST_IDS.executionHeaderBackBtn).click();
            await page.goto(`/executions/${execV2Id}`);
            await expect(
                page.getByTestId(TEST_IDS.executionWorkflowVersionBadge),
            ).toContainText('v2');
            await expect(page.getByTestId(TEST_IDS.taskNode('http_buggy'))).toBeVisible();
        });

        test('[Scenario][Tier4][F4][F6][F9][F12] Compliance audit review across Studio mutations, sidebar /audits filters, and diff inspection', async ({
            page,
        }) => {
            const wfId = simState.resolveWorkflowId('wf-1');
            await page.goto(`/workflows/${wfId}`);
            await page.getByTestId(TEST_IDS.workflowNameInput).fill('Compliance Flow');
            await page.getByTestId(TEST_IDS.saveWorkflowBtn).click();
            await expect(page.getByTestId(TEST_IDS.studioStatusMessage)).toContainText(
                'Workflow saved',
            );
            await page.getByTestId(TEST_IDS.publishWorkflowBtn).click();
            await page.getByTestId(TEST_IDS.publishChangeNoteInput).fill('Compliance sign-off');
            await page.getByTestId(TEST_IDS.publishConfirmBtn).click();
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadge)).toHaveText('Published v1');

            await page.getByTestId(TEST_IDS.backToWorkflowsBtn).click();
            await page.getByTestId(TEST_IDS.navLinkAudits).click();
            await expect(page).toHaveURL('/audits');

            const actorFilter = simState.liveActorEmail ?? 'e2e-user@workflow.local';
            await page.getByTestId(TEST_IDS.auditsFilterWorkflow).selectOption(wfId);
            await page.getByTestId(TEST_IDS.auditsFilterActor).fill(actorFilter);
            await page.getByTestId(TEST_IDS.auditsFilterAction).selectOption('DRAFT_UPDATED');

            const draftAuditId = await simState.resolveLatestAuditId('wf-1', 'DRAFT_UPDATED');
            await expect(page.getByTestId(TEST_IDS.auditRow(draftAuditId))).toBeVisible();
            await page.getByTestId(TEST_IDS.auditDiffToggle(draftAuditId)).click();
            await expect(page.getByTestId(TEST_IDS.auditDiffPanel(draftAuditId))).toContainText(
                "Changed from 'Order Processing' to 'Compliance Flow'",
            );
        });

        test('[Scenario][Tier4][F1][F5][F7][F11][F12][F13] Unpublish & re-publish recovery preserving historical execution pinning', async ({
            page,
        }) => {
            const trigger = buildFormTrigger();
            const v1 = buildVersionDetail('wf-1', 1, {
                name: 'Order Processing v1',
                tasks: [buildHttpTask('http_1', 'Fetch Order', 'https://api.example.com/v1')],
                trigger,
            });
            const wfId = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    name: 'Order Processing v1',
                    status: 'PUBLISHED',
                    publishedVersion: 1,
                    hasUnpublishedChanges: false,
                    trigger,
                }),
                [v1],
            );
            const execId = await simState.seedExecution(
                buildExecution({
                    id: 'exec-before-unpub',
                    workflowId: 'wf-1',
                    workflowVersion: 1,
                    triggeredBy: 'FORM',
                }),
            );

            // Unpublish in Studio -> verify Draft badge on List
            await page.goto(`/workflows/${wfId}`);
            await page.getByTestId(TEST_IDS.studioMoreActionsBtn).click();
            await page.getByTestId(TEST_IDS.unpublishWorkflowMenuItem).click();
            await page.getByTestId(TEST_IDS.unpublishConfirmBtn).click();
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadge)).toHaveText('Draft');

            // Re-publish via Restore v1 & Publish -> advances to v2
            await page.getByTestId(TEST_IDS.versionHistoryBtn).click();
            await page.getByTestId(TEST_IDS.restoreVersionBtn(1)).click();
            await page.getByTestId(TEST_IDS.restoreModePublish).click();
            await page.getByTestId(TEST_IDS.restoreConfirmBtn).click();
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadge)).toHaveText('Published v2');

            // Verify Executions List & Execution Detail still show historical execution pinned to v1
            await page.getByTestId(TEST_IDS.backToWorkflowsBtn).click();
            await page.getByTestId(TEST_IDS.navLinkExecutions).click();
            await expect(
                page.getByTestId(TEST_IDS.executionVersionBadge(execId)),
            ).toContainText('v1');
            await page.getByTestId(TEST_IDS.openExecutionLink(execId)).click();
            await expect(
                page.getByTestId(TEST_IDS.executionWorkflowVersionBadge),
            ).toContainText('v1');
        });
    });
});
