// Should read the rules before creating/updating the test files
import { test, expect } from '@playwright/test';
import { setupAuthenticatedSession } from '@/test-utils/e2e/setupAuthenticatedSession';
import type { PageResponse, WorkflowAuditLog, WorkflowDefinition } from '@/types/api';

const WORKFLOWS: WorkflowDefinition[] = [
    { id: 'wf-1', name: 'Order Intake', tasks: [] },
    { id: 'wf-2', name: 'Billing Sync', tasks: [] },
];

const AUDITS: WorkflowAuditLog[] = [
    {
        id: 'aud-1',
        organizationId: 'org-e2e-1',
        workflowDefinitionId: 'wf-1',
        workflowName: 'Order Intake',
        action: 'PUBLISHED',
        actorEmail: 'alice@workflow.local',
        version: 2,
        publishedVersion: 2,
        summary: 'Published v2',
        changes: [
            { field: 'name', changeType: 'MODIFIED', detail: 'Orders -> Order Intake' },
        ],
        timestamp: '2026-12-24T12:00:00Z',
    },
    {
        id: 'aud-2',
        organizationId: 'org-e2e-1',
        workflowDefinitionId: 'wf-removed',
        workflowName: 'Legacy Importer',
        action: 'DELETED',
        actorEmail: null,
        actorUserId: null,
        version: 1,
        summary: 'Deleted workflow Legacy Importer',
        timestamp: '2026-12-23T11:00:00Z',
    },
];

test.describe('Workflow Audits Navigation & Filtering', () => {
    test.beforeEach(async ({ page }) => {
        await setupAuthenticatedSession(page);
        await page.route('**/rest/workflows', (route) => route.fulfill({ json: WORKFLOWS }));
    });

    test('[Happy] navigates via sidebar Audits link, filters by action, and expands diff panel', async ({
        page,
    }) => {
        await page.route('**/rest/audits*', (route) => {
            const url = new URL(route.request().url());
            const action = url.searchParams.get('action');
            const filtered = action
                ? AUDITS.filter((item) => item.action === action)
                : AUDITS;
            const response: PageResponse<WorkflowAuditLog> = {
                content: filtered,
                totalElements: filtered.length,
                totalPages: 1,
                number: 0,
                size: 20,
            };
            return route.fulfill({ json: response });
        });

        await page.goto('/');
        await page.getByTestId('nav-link-audits').click();

        await expect(page).toHaveURL('/audits');
        await expect(page.getByTestId('audits-page-heading')).toBeVisible();
        await expect(page.getByTestId('audit-row-aud-1')).toBeVisible();
        await expect(page.getByTestId('audit-row-aud-2')).toBeVisible();

        await page.getByTestId('audit-diff-toggle-aud-1').click();
        await expect(page.getByTestId('audit-diff-panel-aud-1')).toContainText(
            'Orders -> Order Intake',
        );

        await page.getByTestId('audits-filter-action').selectOption('PUBLISHED');
        await expect(page.getByTestId('audit-row-aud-1')).toBeVisible();
        await expect(page.getByTestId('audit-row-aud-2')).not.toBeVisible();
    });

    test('native date controls follow the applied light and dark theme', async ({ page }) => {
        await page.route('**/rest/audits*', (route) => route.fulfill({
            json: { content: [], totalElements: 0, totalPages: 0, number: 0, size: 20 },
        }));
        await page.emulateMedia({ colorScheme: 'light' });
        await page.goto('/audits');

        const from = page.getByTestId('audits-filter-from');
        const to = page.getByTestId('audits-filter-to');
        await expect(page.locator('html')).toHaveClass(/\blight\b/);
        await expect(from).toHaveCSS('color-scheme', 'light');
        await expect(to).toHaveCSS('color-scheme', 'light');

        await page.emulateMedia({ colorScheme: 'dark' });
        await expect(page.locator('html')).toHaveClass(/\bdark\b/);
        await expect(from).toHaveCSS('color-scheme', 'dark');
        await expect(to).toHaveCSS('color-scheme', 'dark');

        // A switch back must clear the dark native affordance too.
        await page.emulateMedia({ colorScheme: 'light' });
        await expect(from).toHaveCSS('color-scheme', 'light');
        await expect(to).toHaveCSS('color-scheme', 'light');
    });

    test('[Negative] displays error banner when org audits endpoint returns 500', async ({
        page,
    }) => {
        await page.route('**/rest/audits*', (route) =>
            route.fulfill({ status: 500, json: { message: 'Audit query failed' } }),
        );

        await page.goto('/audits');
        await expect(page.getByTestId('audits-error-banner')).toBeVisible();
        await expect(page.getByTestId('audits-error-banner')).toContainText('Audit query failed');
        await expect(page.getByTestId('audits-table-container')).not.toBeVisible();
    });

    test('[Edge] shows empty state when filters match zero events and clears filters cleanly', async ({
        page,
    }) => {
        await page.route('**/rest/audits*', (route) => {
            const url = new URL(route.request().url());
            const action = url.searchParams.get('action');
            const filtered = action
                ? AUDITS.filter((item) => item.action === action)
                : AUDITS;
            return route.fulfill({
                json: {
                    content: filtered,
                    totalElements: filtered.length,
                    totalPages: filtered.length ? 1 : 0,
                    number: 0,
                    size: 20,
                },
            });
        });

        await page.goto('/audits');
        await expect(page.getByTestId('audits-table-container')).toBeVisible();

        await page.getByTestId('audits-filter-action').selectOption('UNPUBLISHED');
        await expect(page.getByTestId('audits-empty-state')).toBeVisible();
        await expect(page.getByTestId('audits-table-container')).not.toBeVisible();

        await page.getByTestId('audits-clear-filters-btn').click();
        await expect(page.getByTestId('audits-table-container')).toBeVisible();
        await expect(page.getByTestId('audit-row-aud-1')).toBeVisible();
    });
});
