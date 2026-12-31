// Should read the rules before creating/updating the test files
import { test, expect } from '@playwright/test';
import { setupAuthenticatedSession } from '@/test-utils/e2e/setupAuthenticatedSession';
import type { WorkflowDefinition, WorkflowVersionDetail } from '@/types/api';

const DRAFT_WORKFLOW: WorkflowDefinition = {
    id: 'wf-1',
    name: 'Orders Draft',
    status: 'PUBLISHED',
    draftVersion: 3,
    publishedVersion: 1,
    hasUnpublishedChanges: true,
    tasks: [
        {
            taskId: 'task_draft',
            type: 'HTTP_TASK',
            parameters: {
                type: 'HTTP_TASK',
                displayName: 'Draft Step',
                url: 'https://draft.example.com',
                method: 'GET',
            },
        },
    ],
    trigger: { type: 'MANUAL' },
};

const VERSION_1_DETAIL: WorkflowVersionDetail = {
    id: 'ver-1',
    workflowDefinitionId: 'wf-1',
    version: 1,
    snapshotType: 'PUBLISHED',
    name: 'Orders v1',
    taskCount: 1,
    triggerType: 'MANUAL',
    publishedAt: '2026-12-24T09:00:00Z',
    tasks: [
        {
            taskId: 'task_v1',
            type: 'HTTP_TASK',
            parameters: {
                type: 'HTTP_TASK',
                displayName: 'Pinned v1 Step',
                url: 'https://v1.example.com',
                method: 'GET',
            },
        },
    ],
    trigger: { type: 'MANUAL' },
};

test.describe('Versioned Executions UI', () => {
    test.beforeEach(async ({ page, baseURL }) => {
        const origin = new URL(baseURL!).origin;
        await page.route('**/*', route => {
            const url = new URL(route.request().url());
            if (url.origin !== origin || url.pathname === '/rest' || url.pathname.startsWith('/rest/')) return route.abort('blockedbyclient');
            return route.continue();
        });
        await setupAuthenticatedSession(page);
    });

    test('[Happy] renders pinned v1 graph, header v1 badge, and list row badges', async ({
        page,
    }) => {
        await page.route('**/rest/executions?*', (route) =>
            route.fulfill({
                json: {
                    content: [
                        {
                            id: 'exec-v1',
                            workflowId: 'wf-1',
                            workflowDefinitionId: 'wf-1',
                            workflowVersion: 1,
                            status: 'COMPLETED',
                            startTime: '2026-12-24T10:00:00Z',
                            endTime: '2026-12-24T10:00:02Z',
                            taskExecutionSummaries: [],
                        },
                        {
                            id: 'exec-draft',
                            workflowId: 'wf-1',
                            workflowDefinitionId: 'wf-1',
                            workflowVersion: null,
                            status: 'COMPLETED',
                            startTime: '2026-12-24T10:05:00Z',
                            endTime: '2026-12-24T10:05:02Z',
                            taskExecutionSummaries: [],
                        },
                    ],
                    totalElements: 2,
                    totalPages: 1,
                    number: 0,
                    size: 30,
                },
            }),
        );
        await page.route('**/rest/executions/exec-v1', (route) =>
            route.fulfill({
                json: {
                    id: 'exec-v1',
                    workflowId: 'wf-1',
                    workflowDefinitionId: 'wf-1',
                    workflowVersion: 1,
                    status: 'COMPLETED',
                    startTime: '2026-12-24T10:00:00Z',
                    endTime: '2026-12-24T10:00:02Z',
                },
            }),
        );
        await page.route('**/rest/executions/exec-v1/tasks', (route) =>
            route.fulfill({ json: [] }),
        );
        await page.route('**/rest/executions/exec-v1/stream', (route) =>
            route.fulfill({ status: 200, contentType: 'text/event-stream', body: '' }),
        );
        await page.route('**/rest/workflows/wf-1/versions/1', (route) =>
            route.fulfill({ json: VERSION_1_DETAIL }),
        );
        await page.route('**/rest/workflows/wf-1', (route) =>
            route.fulfill({ json: DRAFT_WORKFLOW }),
        );

        await page.goto('/executions');
        await expect(page.getByTestId('execution-version-badge-exec-v1')).toHaveText('v1');
        await expect(page.getByTestId('execution-draft-badge-exec-draft')).toHaveText('Draft');

        await page.getByTestId('open-execution-link-exec-v1').click();
        await expect(page).toHaveURL('/executions/exec-v1');
        await expect(page.getByTestId('execution-workflow-version-badge')).toHaveText('v1');
        await expect(page.getByTestId('execution-version-fallback-banner')).not.toBeVisible();
        await expect(page.getByTestId('task-node-task_v1')).toBeVisible();
        await expect(page.getByTestId('task-node-task_draft')).not.toBeVisible();
    });

    test('[Negative] shows unavailable state without substituting draft when pinned version returns 404', async ({
        page,
    }) => {
        await page.route('**/rest/executions/exec-fb', (route) =>
            route.fulfill({
                json: {
                    id: 'exec-fb',
                    workflowId: 'wf-1',
                    workflowVersion: 99,
                    status: 'COMPLETED',
                    startTime: '2026-12-24T10:00:00Z',
                },
            }),
        );
        await page.route('**/rest/executions/exec-fb/tasks', (route) =>
            route.fulfill({ json: [] }),
        );
        await page.route('**/rest/executions/exec-fb/stream', (route) =>
            route.fulfill({ status: 200, contentType: 'text/event-stream', body: '' }),
        );
        await page.route('**/rest/workflows/wf-1/versions/99', (route) =>
            route.fulfill({ status: 404, json: { message: 'Snapshot not found' } }),
        );
        await page.route('**/rest/workflows/wf-1', (route) =>
            route.fulfill({ json: DRAFT_WORKFLOW }),
        );

        await page.goto('/executions/exec-fb');
        await expect(page.getByTestId('execution-version-fallback-banner')).toBeVisible();
        await expect(page.getByTestId('execution-workflow-version-badge')).toHaveText('v99');
        await expect(page.getByTestId('execution-canvas-container')).toHaveCount(0);
        await expect(page.getByTestId('task-node-task_draft')).toHaveCount(0);
        await expect(page.getByRole('button', { name: 'Retry snapshot' })).toBeVisible();
    });

    test('[Edge] shows Draft badge on draft execution (workflowVersion=null) and wraps cleanly at 360px', async ({
        page,
    }) => {
        await page.setViewportSize({ width: 360, height: 780 });
        await page.route('**/rest/executions/exec-draft', (route) =>
            route.fulfill({
                json: {
                    id: 'exec-draft',
                    workflowId: 'wf-1',
                    workflowVersion: null,
                    status: 'COMPLETED',
                    startTime: '2026-12-24T10:00:00Z',
                },
            }),
        );
        await page.route('**/rest/executions/exec-draft/tasks', (route) =>
            route.fulfill({ json: [] }),
        );
        await page.route('**/rest/executions/exec-draft/stream', (route) =>
            route.fulfill({ status: 200, contentType: 'text/event-stream', body: '' }),
        );
        await page.route('**/rest/workflows/wf-1', (route) =>
            route.fulfill({ json: DRAFT_WORKFLOW }),
        );

        await page.goto('/executions/exec-draft');
        await expect(page.getByTestId('execution-draft-badge')).toHaveText('Draft');
        await expect(page.getByTestId('execution-workflow-version-badge')).not.toBeVisible();
        await expect(page.getByTestId('task-node-task_draft')).toBeVisible();
    });
});
