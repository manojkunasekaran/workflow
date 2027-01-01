// Should read the rules before creating/updating the test files
import { test, expect } from '@playwright/test';
import {
    TEST_IDS,
    buildAuditLog,
    buildHttpTask,
    buildVersionDetail,
    buildWorkflow,
    isLiveBackendMode,
    setupVersioningSimulation,
    type SimulatorInterceptor,
    type VersioningSimulatorState,
} from './e2e-versioning-helpers';
import type {
    PublishWorkflowResponse,
    WorkflowDefinition,
    WorkflowVersionDetail,
} from '@/types/api';

let simState: VersioningSimulatorState;
let activeInterceptor: SimulatorInterceptor | null = null;

test.describe('Studio Versioning, Publish/Unpublish, History Drawer & Restore (F1, F3, F4, F6, F7, F11)', () => {
    test.beforeEach(async ({ page }) => {
        activeInterceptor = null;
        simState = await setupVersioningSimulation(page, {
            workflows: [buildWorkflow()],
            interceptor: async (ctx) => (activeInterceptor ? activeInterceptor(ctx) : false),
        });
    });

    test.describe('Tier 1 — Happy Paths', () => {
        test('[Happy][F1][F7][F11] edit draft workflow, save draft, and publish v1 with changeNote', async ({
            page,
        }) => {
            const wfId = simState.resolveWorkflowId('wf-1');
            await page.goto(`/workflows/${wfId}`);

            await expect(page.getByTestId(TEST_IDS.workflowStatusBadge)).toHaveText('Draft');
            await expect(page.getByTestId(TEST_IDS.versionHistoryBtn)).toBeEnabled();
            await expect(page.getByTestId(TEST_IDS.saveWorkflowBtn)).toBeDisabled();

            await page.getByTestId(TEST_IDS.workflowNameInput).fill('Invoice Sync Flow');
            await expect(page.getByTestId(TEST_IDS.unsavedBadge)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.saveWorkflowBtn)).toBeEnabled();

            await page.getByTestId(TEST_IDS.saveWorkflowBtn).click();
            await expect(page.getByTestId(TEST_IDS.studioStatusMessage)).toContainText('Workflow saved');
            await expect(page.getByTestId(TEST_IDS.saveWorkflowBtn)).toBeDisabled();
            await expect(page.getByTestId(TEST_IDS.unsavedBadge)).not.toBeVisible();

            await page.getByTestId(TEST_IDS.publishWorkflowBtn).click();
            await expect(page.getByTestId(TEST_IDS.publishWorkflowDialog)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.publishSaveFirstNotice)).not.toBeVisible();

            await page.getByTestId(TEST_IDS.publishChangeNoteInput).fill('Initial v1 release');
            await page.getByTestId(TEST_IDS.publishConfirmBtn).click();

            await expect(page.getByTestId(TEST_IDS.publishWorkflowDialog)).not.toBeVisible();
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadge)).toHaveText('Published v1');
            await expect(page.getByTestId(TEST_IDS.studioStatusMessage)).toContainText(
                'Published version v1',
            );
            await expect(page.getByTestId(TEST_IDS.publishWorkflowBtn)).toBeDisabled();
        });

        test('[Happy][F1][F7][F11] editing published workflow shows indicator and banner, quick-publish advances to v2', async ({
            page,
        }) => {
            const v1 = buildVersionDetail('wf-1', 1, { name: 'Order Processing' });
            const wfId = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    status: 'PUBLISHED',
                    draftVersion: 1,
                    publishedVersion: 1,
                    hasUnpublishedChanges: false,
                }),
                [v1],
            );

            await page.goto(`/workflows/${wfId}`);

            await expect(page.getByTestId(TEST_IDS.workflowStatusBadge)).toHaveText('Published v1');
            await expect(page.getByTestId(TEST_IDS.unpublishedChangesBanner)).not.toBeVisible();
            await expect(page.getByTestId(TEST_IDS.unpublishedChangesIndicator)).not.toBeVisible();

            await page.getByTestId(TEST_IDS.workflowNameInput).fill('Order Processing v2 Draft');
            await expect(page.getByTestId(TEST_IDS.unsavedBadge)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.unpublishedChangesBanner)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.unpublishedChangesBanner)).toContainText(
                'Live triggers are running v1',
            );

            await page.getByTestId(TEST_IDS.saveWorkflowBtn).click();
            await expect(page.getByTestId(TEST_IDS.unpublishedChangesIndicator)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.unpublishedChangesBanner)).toBeVisible();

            await page.getByTestId(TEST_IDS.bannerPublishBtn).click();
            await expect(page.getByTestId(TEST_IDS.publishWorkflowDialog)).toBeVisible();
            await page.getByTestId(TEST_IDS.publishChangeNoteInput).fill('Promote v2 changes');
            await page.getByTestId(TEST_IDS.publishConfirmBtn).click();

            await expect(page.getByTestId(TEST_IDS.workflowStatusBadge)).toHaveText('Published v2');
            await expect(page.getByTestId(TEST_IDS.unpublishedChangesBanner)).not.toBeVisible();
            await expect(page.getByTestId(TEST_IDS.unpublishedChangesIndicator)).not.toBeVisible();
        });

        test('[Happy][F3][F7][F11] unpublish live workflow via More menu with reason preserves version history', async ({
            page,
        }) => {
            const v1 = buildVersionDetail('wf-1', 1, { name: 'Order Processing' });
            const wfId = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    status: 'PUBLISHED',
                    draftVersion: 1,
                    publishedVersion: 1,
                    hasUnpublishedChanges: false,
                }),
                [v1],
            );

            await page.goto(`/workflows/${wfId}`);
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadge)).toHaveText('Published v1');

            await page.getByTestId(TEST_IDS.studioMoreActionsBtn).click();
            await page.getByTestId(TEST_IDS.unpublishWorkflowMenuItem).click();
            await expect(page.getByTestId(TEST_IDS.unpublishWorkflowDialog)).toBeVisible();

            await page
                .getByTestId(TEST_IDS.unpublishNoteInput)
                .fill('Pausing webhook ingestion for maintenance');
            await page.getByTestId(TEST_IDS.unpublishConfirmBtn).click();

            await expect(page.getByTestId(TEST_IDS.unpublishWorkflowDialog)).not.toBeVisible();
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadge)).toHaveText('Draft');
            await expect(page.getByTestId(TEST_IDS.studioStatusMessage)).toContainText(
                'Workflow unpublished',
            );

            // Immutable version snapshot remains preserved in History Drawer
            await page.getByTestId(TEST_IDS.versionHistoryBtn).click();
            await expect(page.getByTestId(TEST_IDS.versionRow(1))).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.versionLiveBadge(1))).not.toBeVisible();
        });

        test('[Happy][F3][F11] Version History drawer displays Live badge, preview detail, and diff vs current draft', async ({
            page,
        }) => {
            const v1 = buildVersionDetail('wf-1', 1, {
                name: 'Order Processing Legacy',
                tasks: [buildHttpTask('http_1', 'Legacy Fetch', 'https://legacy.example.com')],
            });
            const v2FirstTask = {
                ...buildHttpTask('http_1', 'Modern Fetch', 'https://api.example.com/v2'),
                nextTaskId: 'http_2',
            };
            const v2 = buildVersionDetail('wf-1', 2, {
                name: 'Order Processing Current',
                tasks: [
                    v2FirstTask,
                    buildHttpTask('http_2', 'Notify ERP', 'https://erp.example.com/notify'),
                ],
                taskCount: 2,
            });
            const wfId = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    name: 'Order Processing Current',
                    status: 'PUBLISHED',
                    draftVersion: 3,
                    publishedVersion: 2,
                    hasUnpublishedChanges: false,
                    tasks: v2.tasks,
                }),
                [v2, v1],
            );

            await page.goto(`/workflows/${wfId}`);
            await page.getByTestId(TEST_IDS.versionHistoryBtn).click();
            await expect(page.getByTestId(TEST_IDS.versionHistoryDrawer)).toBeVisible();

            await expect(page.getByTestId(TEST_IDS.versionLiveBadge(2))).toHaveText('Live');
            await expect(page.getByTestId(TEST_IDS.versionPreviewPanel)).toContainText(
                'Snapshot v2',
            );
            await expect(page.getByTestId(TEST_IDS.versionDiffSummary)).toContainText(
                'Matches draft',
            );

            await page.getByTestId(TEST_IDS.versionRow(1)).click();
            await expect(page.getByTestId(TEST_IDS.versionPreviewPanel)).toContainText(
                'Snapshot v1',
            );
            await expect(page.getByTestId(TEST_IDS.versionDiffSummary)).toContainText(
                'Differs from draft',
            );
            await expect(page.getByTestId(TEST_IDS.versionDiffSummary)).toContainText(
                'Order Processing Legacy',
            );
            await expect(page.getByTestId(TEST_IDS.versionDiffSummary)).toContainText(
                'Added in draft',
            );
        });

        test('[Happy][F7][F11] restore historical version to Draft shows dirty warning when studio edited, creates backup, and leaves live version unchanged', async ({
            page,
        }) => {
            const v1 = buildVersionDetail('wf-1', 1, {
                name: 'Order Processing v1',
                changeNote: 'Known good v1',
            });
            const v2 = buildVersionDetail('wf-1', 2, {
                name: 'Order Processing v2',
                changeNote: 'Current live v2',
            });
            const wfId = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    name: 'Order Processing Dirty Draft',
                    status: 'PUBLISHED',
                    draftVersion: 3,
                    publishedVersion: 2,
                    hasUnpublishedChanges: true,
                }),
                [v2, v1],
            );

            await page.goto(`/workflows/${wfId}`);

            // When studio has no unsaved local edits, restore-dirty-warning is hidden
            await page.getByTestId(TEST_IDS.versionHistoryBtn).click();
            await page.getByTestId(TEST_IDS.restoreVersionBtn(1)).click();
            await expect(page.getByTestId(TEST_IDS.restoreVersionDialog)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.restoreDirtyWarning)).not.toBeVisible();
            await page.keyboard.press('Escape');
            await expect(page.getByTestId(TEST_IDS.restoreVersionDialog)).not.toBeVisible();
            await page.keyboard.press('Escape');
            await expect(page.getByTestId(TEST_IDS.versionHistoryDrawer)).not.toBeVisible();

            // Make unsaved local edit in studio -> restore-dirty-warning is shown
            await page.getByTestId(TEST_IDS.workflowNameInput).fill('Order Processing Unsaved Edit');
            await expect(page.getByTestId(TEST_IDS.unsavedBadge)).toBeVisible();

            await page.getByTestId(TEST_IDS.versionHistoryBtn).click();
            await page.getByTestId(TEST_IDS.restoreVersionBtn(1)).click();
            await expect(page.getByTestId(TEST_IDS.restoreVersionDialog)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.restoreDirtyWarning)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.restoreModeDraft)).toHaveAttribute(
                'aria-checked',
                'true',
            );
            await page.getByTestId(TEST_IDS.restoreChangeNoteInput).fill('Stage v1 in draft');
            await page.getByTestId(TEST_IDS.restoreConfirmBtn).click();

            await expect(page.getByTestId(TEST_IDS.restoreVersionDialog)).not.toBeVisible();
            await expect(page.getByTestId(TEST_IDS.workflowNameInput)).toHaveValue(
                'Order Processing v1',
            );
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadge)).toHaveText('Published v2');
            await expect(page.getByTestId(TEST_IDS.unpublishedChangesIndicator)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.studioStatusMessage)).toContainText(
                'Restored v1 to Draft',
            );

            // PRE_RESTORE_BACKUP v3 should now appear in Versions tab
            await page.getByTestId(TEST_IDS.versionsRefreshBtn).click();
            await expect(page.getByTestId(TEST_IDS.versionRow(3))).toContainText('Backup');
        });

        test('[Happy][F4][F6][F11] Drawer Audit Log tab shows events, expands structured diff, and filters by action', async ({
            page,
        }) => {
            await simState.seedAudits([
                buildAuditLog({
                    id: 'aud-create',
                    workflowDefinitionId: 'wf-1',
                    action: 'CREATED',
                    actorEmail: 'alice@workflow.local',
                    version: 1,
                    summary: 'Created workflow',
                    changes: [],
                    timestamp: '2026-12-24T10:00:00Z',
                }),
                buildAuditLog({
                    id: 'aud-draft',
                    workflowDefinitionId: 'wf-1',
                    action: 'DRAFT_UPDATED',
                    actorEmail: 'bob@workflow.local',
                    version: 2,
                    summary: 'Updated retry timeout',
                    changes: [{ field: 'tasks[0].url', changeType: 'MODIFIED', detail: 'v2 URL' }],
                    timestamp: '2026-12-24T11:00:00Z',
                }),
                buildAuditLog({
                    id: 'aud-pub',
                    workflowDefinitionId: 'wf-1',
                    action: 'PUBLISHED',
                    actorEmail: 'alice@workflow.local',
                    version: 2,
                    publishedVersion: 1,
                    summary: 'Published v1 to production',
                    changes: [
                        { field: 'status', changeType: 'UPDATED', detail: 'DRAFT -> PUBLISHED' },
                    ],
                    timestamp: '2026-12-24T11:30:00Z',
                }),
            ]);

            const wfId = simState.resolveWorkflowId('wf-1');
            const pubId = isLiveBackendMode()
                ? await simState.resolveLatestAuditId('wf-1', 'PUBLISHED')
                : simState.resolveAuditId('aud-pub');
            const draftId = isLiveBackendMode()
                ? await simState.resolveLatestAuditId('wf-1', 'DRAFT_UPDATED')
                : simState.resolveAuditId('aud-draft');
            const createId = isLiveBackendMode()
                ? await simState.resolveLatestAuditId('wf-1', 'CREATED')
                : simState.resolveAuditId('aud-create');

            await page.goto(`/workflows/${wfId}`);
            await page.getByTestId(TEST_IDS.versionHistoryBtn).click();
            await page.getByTestId(TEST_IDS.historyTabAudits).click();

            await expect(page.getByTestId(TEST_IDS.auditRow(pubId))).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.auditRow(draftId))).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.auditRow(createId))).toBeVisible();

            await page.getByTestId(TEST_IDS.auditDiffToggle(pubId)).click();
            await expect(page.getByTestId(TEST_IDS.auditDiffPanel(pubId))).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.auditDiffPanel(pubId))).toContainText(
                /PUBLISHED|v1/,
            );

            await page.getByTestId(TEST_IDS.drawerAuditActionFilter).selectOption('DRAFT_UPDATED');
            await expect(page.getByTestId(TEST_IDS.auditRow(draftId))).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.auditRow(pubId))).not.toBeVisible();
            await expect(page.getByTestId(TEST_IDS.auditRow(createId))).not.toBeVisible();
        });
    });

    test.describe('Tier 2 — Negative, Boundary & Edge Cases', () => {
        test('[Negative][F7][F11] Publish dialog rejects >500 char changeNote and shows server 400 error banner', async ({
            page,
        }) => {
            const wfId = simState.resolveWorkflowId('wf-1');
            activeInterceptor = async ({ method, pathname, route }) => {
                if (method === 'POST' && pathname === `/workflows/${wfId}/publish`) {
                    await route.fulfill({
                        status: 400,
                        json: { message: 'Trigger validation failed: cron expression invalid' },
                    });
                    return true;
                }
                return false;
            };

            await page.goto(`/workflows/${wfId}`);
            await page.getByTestId(TEST_IDS.publishWorkflowBtn).click();
            await expect(page.getByTestId(TEST_IDS.publishWorkflowDialog)).toBeVisible();

            await page.getByTestId(TEST_IDS.publishChangeNoteInput).fill('a'.repeat(501));
            await expect(page.getByTestId(TEST_IDS.publishChangeNoteError)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.publishConfirmBtn)).toBeDisabled();

            await page.getByTestId(TEST_IDS.publishChangeNoteInput).fill('Valid release note');
            await expect(page.getByTestId(TEST_IDS.publishConfirmBtn)).toBeEnabled();
            await page.getByTestId(TEST_IDS.publishConfirmBtn).click();

            await expect(page.getByTestId(TEST_IDS.publishDialogError)).toContainText(
                'Trigger validation failed: cron expression invalid',
            );
            await expect(page.getByTestId(TEST_IDS.publishWorkflowDialog)).toBeVisible();

            await page.keyboard.press('Escape');
            await expect(page.getByTestId(TEST_IDS.publishWorkflowDialog)).not.toBeVisible();
        });

        test('[Negative][F7][F11] Unpublish dialog rejects >500 char note, shows server error, and dismisses via Escape', async ({
            page,
        }) => {
            const wfId = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    status: 'PUBLISHED',
                    publishedVersion: 1,
                    hasUnpublishedChanges: false,
                }),
            );
            activeInterceptor = async ({ method, pathname, route }) => {
                if (method === 'POST' && pathname === `/workflows/${wfId}/unpublish`) {
                    await route.fulfill({
                        status: 500,
                        json: { message: 'Scheduler deactivation failed' },
                    });
                    return true;
                }
                return false;
            };

            await page.goto(`/workflows/${wfId}`);
            await page.getByTestId(TEST_IDS.studioMoreActionsBtn).click();
            await page.getByTestId(TEST_IDS.unpublishWorkflowMenuItem).click();
            await expect(page.getByTestId(TEST_IDS.unpublishWorkflowDialog)).toBeVisible();

            await page.getByTestId(TEST_IDS.unpublishNoteInput).fill('x'.repeat(501));
            await expect(page.getByTestId(TEST_IDS.unpublishNoteError)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.unpublishConfirmBtn)).toBeDisabled();

            await page.getByTestId(TEST_IDS.unpublishNoteInput).fill('Valid note');
            await page.getByTestId(TEST_IDS.unpublishConfirmBtn).click();
            await expect(page.getByTestId(TEST_IDS.unpublishDialogError)).toContainText(
                'Scheduler deactivation failed',
            );

            await page.keyboard.press('Escape');
            await expect(page.getByTestId(TEST_IDS.unpublishWorkflowDialog)).not.toBeVisible();
        });

        test('[Negative][F7][F11] Restore dialog rejects >500 char note, shows 404 error banner, and dismisses via Escape', async ({
            page,
        }) => {
            const v1 = buildVersionDetail('wf-1', 1);
            const wfId = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    status: 'PUBLISHED',
                    publishedVersion: 1,
                    hasUnpublishedChanges: false,
                }),
                [v1],
            );
            activeInterceptor = async ({ method, pathname, route }) => {
                if (method === 'POST' && pathname === `/workflows/${wfId}/versions/1/restore`) {
                    await route.fulfill({
                        status: 404,
                        json: { message: 'Target snapshot v1 no longer exists' },
                    });
                    return true;
                }
                return false;
            };

            await page.goto(`/workflows/${wfId}`);
            await page.getByTestId(TEST_IDS.versionHistoryBtn).click();
            await page.getByTestId(TEST_IDS.restoreVersionBtn(1)).click();
            await expect(page.getByTestId(TEST_IDS.restoreVersionDialog)).toBeVisible();

            await page.getByTestId(TEST_IDS.restoreChangeNoteInput).fill('r'.repeat(501));
            await expect(page.getByTestId(TEST_IDS.restoreChangeNoteError)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.restoreConfirmBtn)).toBeDisabled();

            await page.getByTestId(TEST_IDS.restoreChangeNoteInput).fill('Rollback note');
            await page.getByTestId(TEST_IDS.restoreConfirmBtn).click();
            await expect(page.getByTestId(TEST_IDS.restoreDialogError)).toContainText(
                'Target snapshot v1 no longer exists',
            );

            await page.keyboard.press('Escape');
            await expect(page.getByTestId(TEST_IDS.restoreVersionDialog)).not.toBeVisible();
        });

        test('[Negative][F11] Drawer renders versions-error-banner, version-detail-error-banner, and audits-error-banner on failures', async ({
            page,
        }) => {
            const v1 = buildVersionDetail('wf-1', 1);
            const wfId = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    status: 'PUBLISHED',
                    publishedVersion: 1,
                    hasUnpublishedChanges: false,
                }),
                [v1],
            );
            let failVersionsList = true;

            activeInterceptor = async ({ method, pathname, route }) => {
                if (method === 'GET' && pathname === `/workflows/${wfId}/versions` && failVersionsList) {
                    await route.fulfill({
                        status: 500,
                        json: { message: 'Versions store offline' },
                    });
                    return true;
                }
                if (method === 'GET' && pathname === `/workflows/${wfId}/versions/1`) {
                    await route.fulfill({
                        status: 404,
                        json: { message: 'Snapshot detail missing' },
                    });
                    return true;
                }
                if (method === 'GET' && pathname === `/workflows/${wfId}/audits`) {
                    await route.fulfill({
                        status: 500,
                        json: { message: 'Audit log service unavailable' },
                    });
                    return true;
                }
                return false;
            };

            await page.goto(`/workflows/${wfId}`);
            await page.getByTestId(TEST_IDS.versionHistoryBtn).click();
            await expect(page.getByTestId(TEST_IDS.versionsErrorBanner)).toContainText(
                'Versions store offline',
            );

            // Recover versions list to observe detail error banner
            failVersionsList = false;
            await page.getByTestId(TEST_IDS.versionsRefreshBtn).click();
            await expect(page.getByTestId(TEST_IDS.versionDetailErrorBanner)).toContainText(
                'Snapshot detail missing',
            );

            await page.getByTestId(TEST_IDS.historyTabAudits).click();
            await expect(page.getByTestId(TEST_IDS.drawerAuditsErrorBanner)).toContainText(
                'Audit log service unavailable',
            );
        });

        test('[Edge][F3][F11] Drawer supports includeBackups toggle filtering, pagination across >10 versions, and empty audits state', async ({
            page,
        }) => {
            const versions = Array.from({ length: 10 }, (_, i) => {
                const ver = 10 - i;
                return buildVersionDetail('wf-1', ver, {
                    snapshotType: 'PUBLISHED',
                    name: `Snapshot ${ver}`,
                });
            });
            const wfId = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    status: 'PUBLISHED',
                    publishedVersion: 10,
                    hasUnpublishedChanges: true,
                }),
                versions,
            );

            await page.goto(`/workflows/${wfId}`);
            // Restore v1 on a dirty draft -> creates PRE_RESTORE_BACKUP at v11 (11 versions total)
            await page.getByTestId(TEST_IDS.versionHistoryBtn).click();
            await page.getByTestId(TEST_IDS.restoreVersionBtn(1)).click();
            await expect(page.getByTestId(TEST_IDS.restoreVersionDialog)).toBeVisible();
            await page.getByTestId(TEST_IDS.restoreConfirmBtn).click();
            await expect(page.getByTestId(TEST_IDS.restoreVersionDialog)).not.toBeVisible();
            await expect(page.getByTestId(TEST_IDS.versionsRefreshBtn)).toBeVisible();
            await page.getByTestId(TEST_IDS.versionsRefreshBtn).click();

            await expect(page.getByTestId(TEST_IDS.versionRow(11))).toContainText('Backup');
            await expect(page.getByTestId(TEST_IDS.versionsPaginationPrev)).toBeDisabled();
            await expect(page.getByTestId(TEST_IDS.versionsPaginationNext)).toBeEnabled();

            // Paginate to page 2 -> v1 visible
            await page.getByTestId(TEST_IDS.versionsPaginationNext).click();
            await expect(page.getByTestId(TEST_IDS.versionRow(1))).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.versionsPaginationNext)).toBeDisabled();

            await page.getByTestId(TEST_IDS.versionsPaginationPrev).click();
            await expect(page.getByTestId(TEST_IDS.versionRow(11))).toBeVisible();

            // Uncheck include backups -> v11 (PRE_RESTORE_BACKUP) hidden
            await page.getByTestId(TEST_IDS.versionsIncludeBackupsToggle).uncheck();
            await expect(page.getByTestId(TEST_IDS.versionRow(11))).not.toBeVisible();
            await expect(page.getByTestId(TEST_IDS.versionRow(10))).toBeVisible();

            // Empty audit log state (filter by DELETED so works cleanly in both simulator & live backend)
            await page.getByTestId(TEST_IDS.historyTabAudits).click();
            await page.getByTestId(TEST_IDS.drawerAuditActionFilter).selectOption('DELETED');
            await expect(page.getByTestId(TEST_IDS.versionHistoryDrawer)).toContainText('0 events');
            await expect(page.getByTestId(TEST_IDS.versionHistoryDrawer)).toContainText(
                'No audit events found',
            );
            await expect(page.getByTestId(TEST_IDS.auditsPaginationNext)).toBeDisabled();
        });

        test('[Edge][F1][F11] Clean published workflow disables Save and Publish; dirty new workflow validates empty tasks and shows save-first notice with tasks', async ({
            page,
        }) => {
            const wfId = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    status: 'PUBLISHED',
                    draftVersion: 1,
                    publishedVersion: 1,
                    hasUnpublishedChanges: false,
                }),
            );

            await page.goto(`/workflows/${wfId}`);
            await expect(page.getByTestId(TEST_IDS.saveWorkflowBtn)).toBeDisabled();
            await expect(page.getByTestId(TEST_IDS.publishWorkflowBtn)).toBeDisabled();

            // Blank /workflows/new blocks publish when 0 tasks are present
            await page.goto('/workflows/new');
            await expect(page.getByTestId(TEST_IDS.versionHistoryBtn)).toBeDisabled();
            await page.getByTestId(TEST_IDS.publishWorkflowBtn).click();
            await expect(page.getByTestId(TEST_IDS.studioStatusMessage)).toContainText(
                'Add at least one task before saving or running.',
            );

            // Templated /workflows/new (unsaved with valid tasks) opens Publish dialog with save-first notice
            await page.goto('/workflows');
            await page.getByTestId(TEST_IDS.templatesDialogBtn).click();
            await page.getByTestId(TEST_IDS.dialogUseTemplate('data-transform')).click();
            await expect(page).toHaveURL('/workflows/new');
            await expect(page.getByTestId(TEST_IDS.versionHistoryBtn)).toBeDisabled();
            await page.getByTestId(TEST_IDS.publishWorkflowBtn).click();
            await expect(page.getByTestId(TEST_IDS.publishSaveFirstNotice)).toBeVisible();
            await page.keyboard.press('Escape');
        });

        test('[Security][F9][F11] masks webhook inbound secret across workflow load, publish, and version snapshot detail', async ({
            page,
        }) => {
            const rawSecret = 'raw-super-secret-webhook-key';
            const wfId = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    name: 'Webhook Secret Masked Flow',
                    trigger: {
                        type: 'WEBHOOK',
                        webhook: {
                            deliveryMode: 'PASSIVE',
                            path: 'orders-hook',
                            method: 'POST',
                            inbound: {
                                verificationMode: 'HEADER_SECRET',
                                headerName: 'X-Webhook-Secret',
                                secret: rawSecret,
                            },
                        },
                    },
                }),
            );

            const wfGetPromise = page.waitForResponse(
                (res) =>
                    res.url().endsWith(`/rest/workflows/${wfId}`) &&
                    res.request().method() === 'GET' &&
                    res.ok(),
            );
            await page.goto(`/workflows/${wfId}`);
            const wfPayload = (await (await wfGetPromise).json()) as WorkflowDefinition;
            expect(wfPayload.trigger?.webhook?.inbound?.hasInboundSecret).toBe(true);
            expect(wfPayload.trigger?.webhook?.inbound?.secret).toBe('••••••••');
            expect(JSON.stringify(wfPayload)).not.toContain(rawSecret);

            const publishPromise = page.waitForResponse(
                (res) =>
                    res.url().endsWith(`/rest/workflows/${wfId}/publish`) &&
                    res.request().method() === 'POST' &&
                    res.ok(),
            );
            await page.getByTestId(TEST_IDS.publishWorkflowBtn).click();
            await page.getByTestId(TEST_IDS.publishConfirmBtn).click();
            const publishPayload = (await (await publishPromise).json()) as PublishWorkflowResponse;
            expect(publishPayload.workflow.trigger?.webhook?.inbound?.hasInboundSecret).toBe(true);
            expect(publishPayload.workflow.trigger?.webhook?.inbound?.secret).toBe('••••••••');
            expect(publishPayload.version.trigger?.webhook?.inbound?.secret).toBe('••••••••');
            expect(JSON.stringify(publishPayload)).not.toContain(rawSecret);

            const versionDetailPromise = page.waitForResponse(
                (res) =>
                    res.url().endsWith(`/rest/workflows/${wfId}/versions/1`) &&
                    res.request().method() === 'GET' &&
                    res.ok(),
            );
            await page.getByTestId(TEST_IDS.versionHistoryBtn).click();
            const verDetailPayload = (await (
                await versionDetailPromise
            ).json()) as WorkflowVersionDetail;
            expect(verDetailPayload.trigger?.webhook?.inbound?.hasInboundSecret).toBe(true);
            expect(verDetailPayload.trigger?.webhook?.inbound?.secret).toBe('••••••••');
            expect(JSON.stringify(verDetailPayload)).not.toContain(rawSecret);
        });
    });
});
