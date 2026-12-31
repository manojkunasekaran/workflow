// Should read the rules before creating/updating the test files
import { test, expect } from '@playwright/test';
import {
    buildExecution, buildHttpTask, buildTaskExecution, buildVersionDetail, buildWorkflow,
    isLiveBackendMode, setupVersioningSimulation,
} from '../../../../tests/e2e-versioning-helpers';

test.beforeEach(async ({ page, baseURL }) => {
    if (isLiveBackendMode()) throw new Error('Execution list regression is synthetic only');
    const origin = new URL(baseURL!).origin;
    await page.route('**/*', route => {
        const url = new URL(route.request().url());
        if (url.origin !== origin || url.pathname === '/rest' || url.pathname.startsWith('/rest/')) {
            return route.abort('blockedbyclient');
        }
        return route.continue();
    });
    const state = await setupVersioningSimulation(page);
    const tasks = [buildHttpTask('http_1', 'Pinned processing', 'https://example.invalid')];
    await state.upsertWorkflow(buildWorkflow({
        name: 'Editable draft should never appear under a pinned badge', tasks,
        status: 'PUBLISHED', publishedVersion: 1,
    }), [buildVersionDetail('wf-1', 1, { name: 'Orders release', tasks })]);
    await state.seedExecution(buildExecution(), [buildTaskExecution()]);
    await state.seedExecution(buildExecution({
        id: 'exec-missing', workflowVersion: 42, status: 'FAILED',
        startTime: '2026-12-24T10:00:00Z',
        taskExecutionSummaries: [{
            taskExecutionId: 'te-failed', taskDefinitionId: 'http_1', status: 'FAILED',
        }],
    }));
});

for (const colorScheme of ['light', 'dark'] as const) {
    test(`[${colorScheme}] honest pinned history and named keyboard navigation`, async ({ page }) => {
        await page.emulateMedia({ colorScheme });
        let draftRequests = 0;
        await page.route('**/rest/workflows/wf-1', route => {
            draftRequests++;
            return route.fallback();
        });
        await page.goto('/executions');
        const region = page.getByRole('region', { name: 'Execution history' });
        const link = region.getByRole('link', { name: /Orders release.*v1.*View execution details/ });
        await expect(link).toBeVisible();
        await expect(page.getByTestId('execution-workflow-name-exec-missing')).toHaveText('Pinned version unavailable');
        await expect(page.getByTestId('execution-version-badge-exec-missing')).toHaveText('v42');
        await expect(page.getByTestId('execution-failed-step-exec-missing')).toHaveText('Step unavailable');
        await expect(region.getByText('Unavailable', { exact: true })).toBeVisible();
        await expect(region.getByText('Editable draft should never appear under a pinned badge')).toHaveCount(0);
        expect(draftRequests).toBe(0);

        await region.focus();
        await page.keyboard.press('Tab');
        await expect(link).toBeFocused();
        await expect.poll(() => link.evaluate(el => {
            const style = getComputedStyle(el);
            const ring = style.boxShadow.match(/(rgb\([^)]+\)) 0px 0px 0px 4px/)?.[1];
            return el.matches(':focus-visible') && ring && ring !== style.backgroundColor ? style.boxShadow : '';
        })).not.toBe('');
        await page.keyboard.press('Enter');
        await expect(page).toHaveURL('/executions/exec-1');
        await expect(page.getByTestId('execution-workflow-version-badge')).toHaveText('v1');
    });
}

test.describe('narrow touch viewport', () => {
    test.use({ hasTouch: true, isMobile: true, viewport: { width: 390, height: 844 } });
    test('virtualized table scrolls within its region and the leading action is a touch target', async ({ page }) => {
        await page.goto('/executions');
        expect(await page.evaluate(() => matchMedia('(pointer: coarse)').matches)).toBe(true);
        const region = page.getByRole('region', { name: 'Execution history' });
        const action = region.getByRole('link', { name: /Orders release.*View execution details/ });
        await expect(action).toBeVisible();
        const dimensions = await region.evaluate(el => ({
            clientWidth: el.clientWidth, scrollWidth: el.scrollWidth,
            viewport: window.innerWidth, x: el.getBoundingClientRect().x, right: el.getBoundingClientRect().right,
        }));
        expect(dimensions.scrollWidth).toBeGreaterThan(dimensions.clientWidth);
        expect(dimensions.x).toBeGreaterThanOrEqual(0);
        expect(dimensions.right).toBeLessThanOrEqual(dimensions.viewport + 1);
        const box = await action.boundingBox();
        expect(box!.width).toBeGreaterThanOrEqual(44);
        expect(box!.height).toBeGreaterThanOrEqual(44);
        expect(box!.x + box!.width).toBeLessThanOrEqual(dimensions.right + 1);
        await region.focus();
        await region.evaluate(el => { el.scrollLeft = el.scrollWidth; });
        await expect.poll(() => region.evaluate(el => el.scrollLeft)).toBeGreaterThan(0);
        const lastHeader = region.getByRole('columnheader', { name: 'Current / Failed Step' });
        const headerBounds = await lastHeader.boundingBox();
        expect(headerBounds!.x + headerBounds!.width).toBeLessThanOrEqual(dimensions.right + 1);
        await region.evaluate(el => { el.scrollLeft = 0; });
        await action.tap();
        await expect(page).toHaveURL('/executions/exec-1');
    });
});

test('initial loading, recoverable error and truthful empty state', async ({ page }) => {
    let release!: () => void;
    const pending = new Promise<void>(resolve => { release = resolve; });
    let recover = false;
    await page.route('**/rest/executions?*', async route => {
        if (!recover) {
            await pending;
            return route.fulfill({ status: 503, json: { message: 'Synthetic upstream failure' } });
        }
        return route.fulfill({ json: {
            content: [], totalElements: 0, totalPages: 0, number: 0, size: 30,
        } });
    });
    await page.goto('/executions');
    try {
        await expect(page.getByRole('status').filter({ hasText: 'Loading executions' })).toBeVisible();
    } finally {
        release();
    }
    const error = page.getByTestId('executions-error-banner');
    await expect(error).toHaveText(/couldn't load executions/);
    await expect(error).not.toHaveText(/Synthetic upstream failure/);
    recover = true;
    await error.getByRole('button', { name: 'Retry' }).click();
    await expect(page.getByTestId('executions-empty-state')).toHaveText(/No executions found/);
    await expect(page.getByTestId('executions-table-container')).toHaveCount(0);
});
