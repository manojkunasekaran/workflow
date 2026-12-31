// Should read the rules before creating/updating the test files
import { test, expect } from '@playwright/test';
import {
    TEST_IDS,
    buildExecution,
    buildFormTrigger,
    buildHttpTask,
    buildTaskExecution,
    buildVersionDetail,
    buildWorkflow,
    isLiveBackendMode,
    setupVersioningSimulation,
    type SimulatorInterceptor,
    type VersioningSimulatorState,
} from './e2e-versioning-helpers';

let simState: VersioningSimulatorState;
let activeInterceptor: SimulatorInterceptor | null = null;

test.describe('Versioned Execution Graph, Header & List Badges (F5, F13)', () => {
    test.beforeEach(async ({ page, baseURL }) => {
        if (!isLiveBackendMode()) {
            const origin = new URL(baseURL!).origin;
            await page.route('**/*', route => {
                const url = new URL(route.request().url());
                if (url.origin !== origin || url.pathname === '/rest' || url.pathname.startsWith('/rest/')) return route.abort('blockedbyclient');
                return route.continue();
            });
        }
        activeInterceptor = null;
        simState = await setupVersioningSimulation(page, {
            workflows: [],
            interceptor: async (ctx) => (activeInterceptor ? activeInterceptor(ctx) : false),
        });
    });

    test.describe('Tier 1 — Happy Paths', () => {
        test('[Happy][F5][F13] pinned execution (workflowVersion=1) loads v1 snapshot graph instead of modified v2 draft', async ({
            page,
        }) => {
            const trigger = buildFormTrigger();
            const v1 = buildVersionDetail('wf-1', 1, {
                name: 'Order Processing v1',
                tasks: [buildHttpTask('http_v1', 'Fetch Legacy Order', 'https://v1.example.com')],
                trigger,
            });
            await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    name: 'Order Processing v1',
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
                    id: 'exec-v1',
                    workflowId: 'wf-1',
                    workflowVersion: 1,
                    taskExecutionSummaries: [
                        {
                            taskExecutionId: 'te-v1',
                            taskDefinitionId: 'http_v1',
                            status: 'COMPLETED',
                        },
                    ],
                }),
                [
                    buildTaskExecution({
                        id: 'te-v1',
                        workflowExecutionId: 'exec-v1',
                        taskDefinitionId: 'http_v1',
                    }),
                ],
            );
            // Advance draft after v1 execution was captured
            await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    name: 'Order Processing Draft v2',
                    status: 'PUBLISHED',
                    draftVersion: 3,
                    publishedVersion: 1,
                    hasUnpublishedChanges: true,
                    tasks: [
                        buildHttpTask('http_v2_draft', 'Fetch New Order', 'https://v2.example.com'),
                    ],
                    trigger,
                }),
            );

            await page.goto(`/executions/${execId}`);
            await expect(page.getByTestId(TEST_IDS.executionCanvasContainer)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.taskNode('http_v1'))).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.taskNode('http_v2_draft'))).not.toBeVisible();
        });

        test('[Happy][F5][F13] ExecutionHeader displays execution-workflow-version-badge for pinned version', async ({
            page,
        }) => {
            const trigger = buildFormTrigger();
            const v1 = buildVersionDetail('wf-1', 1, {
                name: 'Payment Router',
                tasks: [buildHttpTask('http_v1', 'Route Payment v1', 'https://pay.example.com/v1')],
                trigger,
            });
            const v2 = buildVersionDetail('wf-1', 2, {
                name: 'Payment Router',
                tasks: [buildHttpTask('http_v2', 'Route Payment', 'https://pay.example.com')],
                trigger,
            });
            await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    name: 'Payment Router',
                    status: 'PUBLISHED',
                    publishedVersion: 2,
                    hasUnpublishedChanges: false,
                    tasks: v2.tasks,
                    trigger,
                }),
                [v2, v1],
            );
            const execId = await simState.seedExecution(
                buildExecution({
                    id: 'exec-hdr',
                    workflowId: 'wf-1',
                    workflowVersion: 2,
                }),
            );

            await page.goto(`/executions/${execId}`);
            await expect(page.getByTestId(TEST_IDS.executionHeaderTitle)).toBeVisible();
            await expect(
                page.getByTestId(TEST_IDS.executionWorkflowVersionBadge),
            ).toContainText('v2');
            await expect(page.getByTestId(TEST_IDS.openWorkflowDefinitionLink)).toContainText(
                'Payment Router',
            );
        });

        test('[Happy][F13] ExecutionsList renders execution-version-badge-${id} on versioned execution rows', async ({
            page,
        }) => {
            const trigger = buildFormTrigger();
            const versions = [1, 2, 3].map((v) =>
                buildVersionDetail('wf-1', v, { name: 'Order Processing', trigger }),
            );
            await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    name: 'Order Processing',
                    status: 'PUBLISHED',
                    publishedVersion: 3,
                    trigger,
                }),
                versions,
            );
            const execId = await simState.seedExecution(
                buildExecution({
                    id: 'exec-list-1',
                    workflowId: 'wf-1',
                    workflowVersion: 3,
                    startTime: '2026-12-24T12:00:00Z',
                }),
            );

            await page.goto('/executions');
            await expect(page.getByTestId(TEST_IDS.executionsTableContainer)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.executionRow(execId))).toBeVisible();
            await expect(
                page.getByTestId(TEST_IDS.executionVersionBadge(execId)),
            ).toContainText('v3');

            await page.getByTestId(TEST_IDS.openExecutionLink(execId)).click();
            await expect(page).toHaveURL(`/executions/${execId}`);
        });

        test('[Happy][F5][F13] draft execution (workflowVersion=null) loads current draft definition graph', async ({
            page,
        }) => {
            const v1 = buildVersionDetail('wf-1', 1, {
                name: 'Order Processing v1',
                tasks: [buildHttpTask('http_pub', 'Published Step', 'https://pub.example.com')],
            });
            await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    name: 'Order Processing Draft',
                    status: 'PUBLISHED',
                    publishedVersion: 1,
                    hasUnpublishedChanges: true,
                    tasks: [
                        buildHttpTask('http_draft', 'Draft Test Step', 'https://draft.example.com'),
                    ],
                }),
                [v1],
            );
            const execId = await simState.seedExecution(
                buildExecution({
                    id: 'exec-draft',
                    workflowId: 'wf-1',
                    workflowVersion: null,
                    triggeredBy: 'TEST',
                }),
            );

            await page.goto(`/executions/${execId}`);
            await expect(page.getByTestId(TEST_IDS.executionCanvasContainer)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.taskNode('http_draft'))).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.taskNode('http_pub'))).not.toBeVisible();
        });

        test('[Happy][F13] refreshing ExecutionHeader reloads pinned version graph and preserves version badge', async ({
            page,
        }) => {
            const trigger = buildFormTrigger();
            const v1 = buildVersionDetail('wf-1', 1, {
                tasks: [buildHttpTask('http_v1', 'Step v1', 'https://v1.example.com')],
                trigger,
            });
            await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    status: 'PUBLISHED',
                    publishedVersion: 1,
                    tasks: v1.tasks,
                    trigger,
                }),
                [v1],
            );
            const execId = await simState.seedExecution(
                buildExecution({
                    id: 'exec-ref',
                    workflowId: 'wf-1',
                    workflowVersion: 1,
                    status: 'RUNNING',
                }),
            );

            await page.goto(`/executions/${execId}`);
            await expect(
                page.getByTestId(TEST_IDS.executionWorkflowVersionBadge),
            ).toContainText('v1');

            if (!isLiveBackendMode()) {
                // Execution transitions to COMPLETED before manual refresh
                simState.executions.set(
                    execId,
                    buildExecution({
                        id: execId,
                        workflowId: 'wf-1',
                        workflowVersion: 1,
                        status: 'COMPLETED',
                    }),
                );
            }

            await page.getByTestId(TEST_IDS.executionHeaderRefreshBtn).click();
            await expect(
                page.getByTestId(TEST_IDS.executionWorkflowVersionBadge),
            ).toContainText('v1');
            await expect(page.getByTestId(TEST_IDS.taskNode('http_v1'))).toBeVisible();
        });
    });

    test.describe('Tier 2 — Negative, Boundary & Edge Cases', () => {
        test('[Negative][F5][F13] shows unavailable state without draft graph when pinned version snapshot returns 404', async ({
            page,
        }) => {
            const trigger = buildFormTrigger();
            const draftTasks = [
                buildHttpTask(
                    'http_fallback',
                    'Fallback Draft Step',
                    'https://fallback.example.com',
                ),
            ];
            const wfId = await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    name: 'Fallback Workflow',
                    status: 'PUBLISHED',
                    publishedVersion: 1,
                    tasks: draftTasks,
                    trigger,
                }),
                isLiveBackendMode()
                    ? [buildVersionDetail('wf-1', 1, { tasks: draftTasks, trigger })]
                    : [],
            );

            let execId: string;
            let expectedVerText = 'v99';
            if (isLiveBackendMode()) {
                execId = await simState.seedExecution(
                    buildExecution({
                        id: 'exec-missing-ver',
                        workflowId: 'wf-1',
                        workflowVersion: 1,
                    }),
                );
                expectedVerText = 'v1';
                activeInterceptor = async ({ method, pathname, route }) => {
                    if (method === 'GET' && pathname === `/workflows/${wfId}/versions/1`) {
                        await route.fulfill({
                            status: 404,
                            json: { message: 'Version snapshot missing' },
                        });
                        return true;
                    }
                    return false;
                };
            } else {
                // Pinned version 99 intentionally absent from versionsByWorkflow (returns 404)
                execId = await simState.seedExecution(
                    buildExecution({
                        id: 'exec-missing-ver',
                        workflowId: 'wf-1',
                        workflowVersion: 99,
                    }),
                );
            }

            await page.goto(`/executions/${execId}`);
            await expect(page.getByTestId('execution-version-fallback-banner')).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.executionCanvasContainer)).toHaveCount(0);
            await expect(page.getByTestId(TEST_IDS.taskNode('http_fallback'))).toHaveCount(0);
            await expect(page.getByRole('button', { name: 'Retry snapshot' })).toBeVisible();
            await expect(
                page.getByTestId(TEST_IDS.executionWorkflowVersionBadge),
            ).toContainText(expectedVerText);
        });

        test('[Negative][F13] renders execution-error-view when GET /executions/:id returns 404', async ({
            page,
        }) => {
            await page.goto('/executions/exec-nonexistent');
            await expect(page.getByTestId(TEST_IDS.executionErrorView)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.executionCanvasContainer)).not.toBeVisible();
        });

        test('[Negative][F13] renders executions-error-banner on ExecutionsList when GET /executions fails with 500', async ({
            page,
        }) => {
            activeInterceptor = async ({ method, pathname, route }) => {
                if (method === 'GET' && pathname === '/executions') {
                    await route.fulfill({
                        status: 500,
                        json: { message: 'Executions store unreachable' },
                    });
                    return true;
                }
                return false;
            };

            await page.goto('/executions');
            await expect(page.getByTestId(TEST_IDS.executionsErrorBanner)).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.executionsTableContainer)).not.toBeVisible();
        });

        test('[Edge][F5][F13] visually distinguishes two executions of the same workflow pinned to v1 vs v2', async ({
            page,
        }) => {
            const trigger = buildFormTrigger();
            const v1 = buildVersionDetail('wf-1', 1, {
                name: 'Multi Version Flow',
                tasks: [buildHttpTask('task_alpha_v1', 'Alpha V1', 'https://v1.example.com')],
                trigger,
            });
            const v2 = buildVersionDetail('wf-1', 2, {
                name: 'Multi Version Flow',
                tasks: [
                    buildHttpTask('task_beta_v2', 'Beta V2', 'https://v2.example.com'),
                    buildHttpTask('task_gamma_v2', 'Gamma V2', 'https://v2b.example.com'),
                ],
                taskCount: 2,
                trigger,
            });
            await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    name: 'Multi Version Flow',
                    status: 'PUBLISHED',
                    publishedVersion: 1,
                    tasks: v1.tasks,
                    trigger,
                }),
                [v1],
            );
            const exec1Id = await simState.seedExecution(
                buildExecution({ id: 'exec-1', workflowId: 'wf-1', workflowVersion: 1 }),
            );

            await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    name: 'Multi Version Flow',
                    status: 'PUBLISHED',
                    publishedVersion: 2,
                    tasks: v2.tasks,
                    trigger,
                }),
                [v2, v1],
            );
            const exec2Id = await simState.seedExecution(
                buildExecution({ id: 'exec-2', workflowId: 'wf-1', workflowVersion: 2 }),
            );

            await page.goto(`/executions/${exec1Id}`);
            await expect(
                page.getByTestId(TEST_IDS.executionWorkflowVersionBadge),
            ).toContainText('v1');
            await expect(page.getByTestId(TEST_IDS.taskNode('task_alpha_v1'))).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.taskNode('task_beta_v2'))).not.toBeVisible();

            await page.goto(`/executions/${exec2Id}`);
            await expect(
                page.getByTestId(TEST_IDS.executionWorkflowVersionBadge),
            ).toContainText('v2');
            await expect(page.getByTestId(TEST_IDS.taskNode('task_beta_v2'))).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.taskNode('task_gamma_v2'))).toBeVisible();
            await expect(page.getByTestId(TEST_IDS.taskNode('task_alpha_v1'))).not.toBeVisible();
        });

        test('[Edge][F13] handles draft execution (workflowVersion=null) in ExecutionsList without rendering a vN label', async ({
            page,
        }) => {
            await simState.upsertWorkflow(
                buildWorkflow({
                    id: 'wf-1',
                    name: 'Draft Test Flow',
                    status: 'DRAFT',
                    publishedVersion: null,
                }),
            );
            const execId = await simState.seedExecution(
                buildExecution({
                    id: 'exec-draft-row',
                    workflowId: 'wf-1',
                    workflowVersion: null,
                    triggeredBy: 'TEST',
                    startTime: '2026-12-24T12:10:00Z',
                }),
            );

            await page.goto('/executions');
            await expect(page.getByTestId(TEST_IDS.executionRow(execId))).toBeVisible();
            await expect(
                page.getByTestId(TEST_IDS.executionRow(execId)),
            ).not.toContainText(/\bv\d+\b/);
            await expect(
                page.getByTestId(TEST_IDS.executionVersionBadge(execId)),
            ).not.toBeVisible();
        });
    });
});
