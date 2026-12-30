// Should read the rules before creating/updating the test files
import { test, expect } from '@playwright/test';
import {
    TEST_IDS,
    buildVersionDetail,
    buildWorkflow,
    isLiveBackendMode,
    setupVersioningSimulation,
    type SimulatorInterceptor,
    type VersioningSimulatorState,
} from './e2e-versioning-helpers';

let simState: VersioningSimulatorState;
let activeInterceptor: SimulatorInterceptor | null = null;

test.describe('Workflow List Status & Version Badges (F1, F12)', () => {
    test.beforeEach(async ({ page }) => {
        activeInterceptor = null;
        simState = await setupVersioningSimulation(page, {
            workflows: [],
            interceptor: async (ctx) => (activeInterceptor ? activeInterceptor(ctx) : false),
        });
    });

    test.describe('Tier 1 — Happy Paths', () => {
        test('[Happy][F1][F12] renders Draft status badge and omits published version badge for never-published workflow', async ({
            page,
        }) => {
            const wfId = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-draft',
                    name: 'Draft Onboarding',
                    status: 'DRAFT',
                    draftVersion: 1,
                    publishedVersion: null,
                    hasUnpublishedChanges: true,
                }),
            );

            await page.goto('/workflows');
            await expect(page.getByTestId(TEST_IDS.workflowTableContainer)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.workflowRow(wfId))).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadgeById(wfId))).toHaveText(
                'Draft',
            );
            await expect(
                page.getByTestId(TEST_IDS.workflowVersionBadgeById(wfId)),
            ).not.toBeVisible();
            await expect(
                page.getByTestId(TEST_IDS.workflowUnpublishedIndicatorById(wfId)),
            ).not.toBeVisible();
        });

        test('[Happy][F1][F12] renders Published status badge and vN version badge for clean published workflow', async ({
            page,
        }) => {
            const wfId = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-pub',
                    name: 'Billing Pipeline',
                    status: 'PUBLISHED',
                    draftVersion: 3,
                    publishedVersion: 3,
                    hasUnpublishedChanges: false,
                }),
            );

            await page.goto('/workflows');
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadgeById(wfId))).toHaveText(
                'Published',
            );
            await expect(page.getByTestId(TEST_IDS.workflowVersionBadgeById(wfId))).toHaveText(
                'v3',
            );
            await expect(
                page.getByTestId(TEST_IDS.workflowUnpublishedIndicatorById(wfId)),
            ).not.toBeVisible();
        });

        test('[Happy][F1][F12] renders unpublished-changes indicator when published workflow has newer draft edits', async ({
            page,
        }) => {
            const wfId = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-dirty',
                    name: 'Webhook Dispatcher',
                    status: 'PUBLISHED',
                    draftVersion: 4,
                    publishedVersion: 2,
                    hasUnpublishedChanges: true,
                }),
            );

            await page.goto('/workflows');
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadgeById(wfId))).toHaveText(
                'Published',
            );
            await expect(page.getByTestId(TEST_IDS.workflowVersionBadgeById(wfId))).toHaveText(
                'v2',
            );
            await expect(
                page.getByTestId(TEST_IDS.workflowUnpublishedIndicatorById(wfId)),
            ).toBeVisible();
        });

        test('[Happy][F12] refresh button fetches updated workflow status and version badges from backend', async ({
            page,
        }) => {
            const wfId = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-refresh',
                    name: 'Sync Leads',
                    status: 'DRAFT',
                    publishedVersion: null,
                    hasUnpublishedChanges: true,
                }),
            );

            await page.goto('/workflows');
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadgeById(wfId))).toHaveText(
                'Draft',
            );

            // Backend publishes workflow externally before user hits Refresh
            await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-refresh',
                    name: 'Sync Leads',
                    status: 'PUBLISHED',
                    draftVersion: 2,
                    publishedVersion: 1,
                    hasUnpublishedChanges: false,
                }),
            );

            await page.getByTestId(TEST_IDS.refreshWorkflowsBtn).click();
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadgeById(wfId))).toHaveText(
                'Published',
            );
            await expect(page.getByTestId(TEST_IDS.workflowVersionBadgeById(wfId))).toHaveText(
                'v1',
            );
        });

        test('[Happy][F12] clicking open workflow button navigates to studio with matching published badge', async ({
            page,
        }) => {
            const wfId = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-nav',
                    name: 'Customer Alerts',
                    status: 'PUBLISHED',
                    draftVersion: 2,
                    publishedVersion: 2,
                    hasUnpublishedChanges: false,
                }),
            );

            await page.goto('/workflows');
            await page.getByTestId(TEST_IDS.openWorkflowBtn(wfId)).click();

            await expect(page).toHaveURL(`/workflows/${wfId}`);
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadge)).toHaveText('Published v2');
        });

        test('[Happy][F12] grid view renders workflow-card with status, version, and unpublished-changes badges', async ({
            page,
        }) => {
            const wfId = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-grid',
                    name: 'Grid View Flow',
                    status: 'PUBLISHED',
                    draftVersion: 3,
                    publishedVersion: 2,
                    hasUnpublishedChanges: true,
                }),
                [buildVersionDetail('wf-grid', 1), buildVersionDetail('wf-grid', 2)],
            );

            await page.goto('/workflows');
            await expect(page.getByTestId(TEST_IDS.workflowTableContainer)).toBeVisible();

            await page.getByTestId(TEST_IDS.viewToggleGrid).click();
            await expect(page.getByTestId(TEST_IDS.workflowCard(wfId))).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadgeById(wfId))).toHaveText(
                'Published',
            );
            await expect(page.getByTestId(TEST_IDS.workflowVersionBadgeById(wfId))).toHaveText(
                'v2',
            );
            await expect(
                page.getByTestId(TEST_IDS.workflowUnpublishedIndicatorById(wfId)),
            ).toBeVisible();

            await page.getByTestId(TEST_IDS.viewToggleList).click();
            await expect(page.getByTestId(TEST_IDS.workflowTableContainer)).toBeVisible();
        });
    });

    test.describe('Tier 2 — Negative, Boundary & Edge Cases', () => {
        test('[Negative][F12] shows workflow-list-error banner and hides table when GET /workflows returns 500', async ({
            page,
        }) => {
            activeInterceptor = async ({ method, pathname, route }) => {
                if (method === 'GET' && pathname === '/workflows') {
                    await route.fulfill({
                        status: 500,
                        json: { message: 'Database unavailable' },
                    });
                    return true;
                }
                return false;
            };

            await page.goto('/workflows');
            await expect(page.getByTestId(TEST_IDS.workflowListError)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.workflowTableContainer)).not.toBeVisible();
        });

        test('[Negative][F1][F12] handles legacy workflow with missing status/publishedVersion fields gracefully as Draft', async ({
            page,
        }) => {
            const legacyWorkflow = buildWorkflow({
                id: 'wf-legacy',
                name: 'Legacy Trigger Flow',
            });
            delete legacyWorkflow.status;
            delete legacyWorkflow.publishedVersion;
            delete legacyWorkflow.draftVersion;
            delete legacyWorkflow.hasUnpublishedChanges;
            const wfId = await simState.upsertWorkflow(legacyWorkflow);

            if (isLiveBackendMode()) {
                activeInterceptor = async ({ method, pathname, route }) => {
                    if (method === 'GET' && pathname === '/workflows') {
                        const res = await route.fetch();
                        const items = (await res.json()) as Array<Record<string, unknown>>;
                        const stripped = items.map((item) => {
                            if (item.id === wfId) {
                                const copy = { ...item };
                                delete copy.status;
                                delete copy.publishedVersion;
                                delete copy.draftVersion;
                                delete copy.hasUnpublishedChanges;
                                return copy;
                            }
                            return item;
                        });
                        await route.fulfill({ status: res.status(), json: stripped });
                        return true;
                    }
                    return false;
                };
            }

            await page.goto('/workflows');
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadgeById(wfId))).toHaveText(
                'Draft',
            );
            await expect(
                page.getByTestId(TEST_IDS.workflowVersionBadgeById(wfId)),
            ).not.toBeVisible();
        });

        test('[Edge][F12] renders empty-state-container when organization has zero workflows', async ({
            page,
        }) => {
            await simState.clearOrgWorkflowsIfLive();
            await page.goto('/workflows');
            await expect(page.getByTestId(TEST_IDS.emptyStateContainer)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.workflowTableContainer)).not.toBeVisible();
        });

        test('[Edge][F1][F12] renders mixed Draft, Published clean, Published dirty, and Unpublished rows accurately', async ({
            page,
        }) => {
            const wfA = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-a',
                    name: 'Alpha Draft',
                    status: 'DRAFT',
                    publishedVersion: null,
                    hasUnpublishedChanges: true,
                }),
            );
            const wfB = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-b',
                    name: 'Beta Live Clean',
                    status: 'PUBLISHED',
                    publishedVersion: 1,
                    hasUnpublishedChanges: false,
                }),
            );
            const wfC = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-c',
                    name: 'Gamma Live Dirty',
                    status: 'PUBLISHED',
                    publishedVersion: 5,
                    hasUnpublishedChanges: true,
                }),
            );

            await page.goto('/workflows');
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadgeById(wfA))).toHaveText(
                'Draft',
            );
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadgeById(wfB))).toHaveText(
                'Published',
            );
            await expect(page.getByTestId(TEST_IDS.workflowVersionBadgeById(wfB))).toHaveText(
                'v1',
            );
            await expect(
                page.getByTestId(TEST_IDS.workflowUnpublishedIndicatorById(wfB)),
            ).not.toBeVisible();
            await expect(page.getByTestId(TEST_IDS.workflowStatusBadgeById(wfC))).toHaveText(
                'Published',
            );
            await expect(page.getByTestId(TEST_IDS.workflowVersionBadgeById(wfC))).toHaveText(
                'v5',
            );
            await expect(
                page.getByTestId(TEST_IDS.workflowUnpublishedIndicatorById(wfC)),
            ).toBeVisible();
        });

        test('[Edge][F12] displays long workflow names and multi-digit version badges cleanly', async ({
            page,
        }) => {
            const longName = 'Enterprise Quarterly Financial Reconciliation and Compliance Pipeline';
            const wfId = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-long',
                    name: longName,
                    status: 'PUBLISHED',
                    draftVersion: 25,
                    publishedVersion: 14,
                    hasUnpublishedChanges: true,
                }),
            );

            await page.goto('/workflows');
            await expect(page.getByTestId(TEST_IDS.workflowName(wfId))).toContainText(longName);
            await expect(page.getByTestId(TEST_IDS.workflowVersionBadgeById(wfId))).toHaveText(
                'v14',
            );
            await expect(
                page.getByTestId(TEST_IDS.workflowUnpublishedIndicatorById(wfId)),
            ).toBeVisible();
        });
    });
});
