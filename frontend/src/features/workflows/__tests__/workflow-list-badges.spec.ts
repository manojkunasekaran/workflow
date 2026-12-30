// Should read the rules before creating/updating the test files
import { test, expect } from '@playwright/test';
import { setupAuthenticatedSession } from '@/test-utils/e2e/setupAuthenticatedSession';
import type { WorkflowDefinition } from '@/types/api';

const WORKFLOWS_FIXTURE: WorkflowDefinition[] = [
    {
        id: 'wf-draft',
        name: 'Draft Intake',
        status: 'DRAFT',
        draftVersion: 1,
        publishedVersion: null,
        hasUnpublishedChanges: true,
        tasks: [],
        createdAt: '2026-12-20T10:00:00Z',
    },
    {
        id: 'wf-clean',
        name: 'Invoice Sync',
        status: 'PUBLISHED',
        draftVersion: 2,
        publishedVersion: 2,
        hasUnpublishedChanges: false,
        tasks: [{ taskId: 't1', type: 'HTTP_TASK', parameters: {} }],
        createdAt: '2026-12-21T10:00:00Z',
    },
    {
        id: 'wf-dirty',
        name: 'Customer Escalations',
        status: 'PUBLISHED',
        draftVersion: 5,
        publishedVersion: 3,
        hasUnpublishedChanges: true,
        tasks: [{ taskId: 't1', type: 'HTTP_TASK', parameters: {} }],
        createdAt: '2026-12-22T10:00:00Z',
    },
];

test.describe('Workflow List Status Badges & Card View', () => {
    test.beforeEach(async ({ page }) => {
        await setupAuthenticatedSession(page);
    });

    test('[Happy] renders status, version, and unpublished badges in both table and grid card views', async ({
        page,
    }) => {
        await page.route('**/rest/workflows', (route) =>
            route.fulfill({ json: WORKFLOWS_FIXTURE }),
        );

        await page.goto('/workflows');
        await expect(page.getByTestId('workflow-table-container')).toBeVisible();
        await expect(page.getByTestId('workflow-status-badge-wf-draft')).toHaveText('Draft');
        await expect(page.getByTestId('workflow-version-badge-wf-draft')).not.toBeVisible();

        await expect(page.getByTestId('workflow-status-badge-wf-clean')).toHaveText('Published');
        await expect(page.getByTestId('workflow-version-badge-wf-clean')).toHaveText('v2');
        await expect(
            page.getByTestId('workflow-unpublished-indicator-wf-clean'),
        ).not.toBeVisible();

        await expect(page.getByTestId('workflow-status-badge-wf-dirty')).toHaveText('Published');
        await expect(page.getByTestId('workflow-version-badge-wf-dirty')).toHaveText('v3');
        await expect(page.getByTestId('workflow-unpublished-indicator-wf-dirty')).toHaveText(
            'Unpublished changes',
        );

        await page.getByTestId('view-toggle-grid').click();
        await expect(page.getByTestId('workflow-card-wf-dirty')).toBeVisible();
        await expect(page.getByTestId('workflow-status-badge-wf-dirty')).toHaveText('Published');
        await expect(page.getByTestId('workflow-version-badge-wf-dirty')).toHaveText('v3');
        await expect(page.getByTestId('workflow-unpublished-indicator-wf-dirty')).toBeVisible();

        await page.getByTestId('view-toggle-list').click();
        await expect(page.getByTestId('workflow-table-container')).toBeVisible();
    });

    test('[Negative] displays error banner and omits table/toggle when workflows API returns 500', async ({
        page,
    }) => {
        await page.route('**/rest/workflows', (route) =>
            route.fulfill({ status: 500, json: { message: 'Server failure' } }),
        );

        await page.goto('/workflows');
        await expect(page.getByTestId('workflow-list-error')).toBeVisible();
        await expect(page.getByTestId('workflow-table-container')).not.toBeVisible();
        await expect(page.getByTestId('view-toggle-grid')).not.toBeVisible();
    });

    test('[Edge] wraps long workflow names cleanly on narrow 360px viewport without obscuring badges', async ({
        page,
    }) => {
        await page.setViewportSize({ width: 360, height: 780 });
        await page.route('**/rest/workflows', (route) =>
            route.fulfill({
                json: [
                    {
                        id: 'wf-long-mobile',
                        name: 'Quarterly Enterprise Financial Reconciliation & Audit Pipeline',
                        status: 'PUBLISHED',
                        publishedVersion: 12,
                        hasUnpublishedChanges: true,
                        tasks: [],
                    },
                ],
            }),
        );

        await page.goto('/workflows');
        await expect(page.getByTestId('workflow-table-container')).toBeVisible();
        await expect(page.getByTestId('workflow-version-badge-wf-long-mobile')).toHaveText('v12');

        await page.getByTestId('view-toggle-grid').click();
        await expect(page.getByTestId('workflow-card-wf-long-mobile')).toBeVisible();
        await expect(page.getByTestId('open-workflow-btn-wf-long-mobile')).toBeVisible();
    });
});
