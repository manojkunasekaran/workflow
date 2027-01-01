// Should read the rules before creating/updating the test files
import { test, expect, type Page } from '@playwright/test';
import {
    buildExecution, buildHttpTask, buildTaskExecution, buildVersionDetail, buildWorkflow,
    isLiveBackendMode, setupVersioningSimulation,
} from '../../../../tests/e2e-versioning-helpers';

async function seedUnavailable(page: Page, baseURL: string, taskReadFails = false) {
    if (isLiveBackendMode()) throw new Error('Historical snapshot regression is synthetic only');
    const origin = new URL(baseURL).origin;
    await page.route('**/*', route => {
        const url = new URL(route.request().url());
        if (url.origin !== origin || url.pathname === '/rest' || url.pathname.startsWith('/rest/')) return route.abort('blockedbyclient');
        return route.continue();
    });
    const state = await setupVersioningSimulation(page);
    const task = buildHttpTask('step-pinned', 'Published step', 'https://example.invalid');
    const detail = buildVersionDetail('wf-1', 99, {
        name: 'Historical release', tasks: [task],
    });
    await state.upsertWorkflow(buildWorkflow({
        name: 'Editable draft must not be shown',
        tasks: [buildHttpTask('step-draft', 'Editable draft step', 'https://draft.example.invalid')],
        status: 'PUBLISHED', publishedVersion: 99,
    }), [detail]);
    await state.seedExecution(buildExecution({
        workflowVersion: 99, status: 'FAILED',
        taskExecutionSummaries: [{ taskExecutionId: 'observed-attempt', taskDefinitionId: 'step-pinned', status: 'FAILED' }],
    }), [
        buildTaskExecution({
            id: 'observed-attempt', taskDefinitionId: 'step-pinned', status: 'FAILED',
            executionData: { internal: 'synthetic-payload-hidden' }, errorMessage: 'synthetic-error-hidden',
        }),
        buildTaskExecution({
            id: 'foreign-attempt', workflowExecutionId: 'foreign-run', taskDefinitionId: 'foreign-step',
        }),
    ]);

    let recover = false;
    let draftReads = 0;
    await page.route('**/rest/workflows/wf-1', route => {
        draftReads++;
        return route.fallback();
    });
    await page.route('**/rest/workflows/wf-1/versions/99', route =>
        recover ? route.fulfill({ json: detail }) : route.fulfill({ status: 404, json: { message: 'synthetic-upstream-hidden' } }),
    );
    if (taskReadFails) {
        await page.route('**/rest/executions/exec-1/tasks', route =>
            recover ? route.fallback() : route.fulfill({ status: 503, json: { message: 'synthetic-task-read-hidden' } }),
        );
    }
    return { allowRecovery: () => { recover = true; }, draftReads: () => draftReads };
}

for (const colorScheme of ['light', 'dark'] as const) {
    test(`[${colorScheme}] unavailable historical snapshot remains honest and keyboard retry restores exact graph`, async ({ page, baseURL }) => {
        await page.emulateMedia({ colorScheme });
        const state = await seedUnavailable(page, baseURL!);
        await page.goto('/executions/exec-1');
        const warning = page.getByTestId('execution-version-fallback-banner');
        await expect(warning).toContainText('Pinned snapshot v99 unavailable');
        await expect(page.getByTestId('execution-workflow-version-badge')).toHaveText('v99');
        await expect(page.getByText('observed-attempt', { exact: true })).toBeVisible();
        await expect(page.getByText('step-pinned', { exact: true })).toBeVisible();
        await expect(page.getByText('foreign-attempt', { exact: true })).toHaveCount(0);
        await expect(page.getByText(/synthetic-payload-hidden|synthetic-error-hidden|synthetic-upstream-hidden/)).toHaveCount(0);
        await expect(page.getByTestId('execution-canvas-container')).toHaveCount(0);
        await expect(page.getByTestId('task-execution-dialog')).toHaveCount(0);
        await expect(page.getByTestId('open-workflow-definition-link')).toHaveCount(0);
        expect(state.draftReads()).toBe(0);

        const retry = page.getByRole('button', { name: 'Retry snapshot' });
        await retry.focus();
        await page.keyboard.press('Shift+Tab');
        await page.keyboard.press('Tab');
        await expect(retry).toBeFocused();
        await expect.poll(() => retry.evaluate(el => {
            const style = getComputedStyle(el);
            const ring = style.boxShadow.match(/(rgb\([^)]+\)) 0px 0px 0px 4px/)?.[1];
            return el.matches(':focus-visible') && ring && ring !== style.backgroundColor ? style.boxShadow : '';
        })).not.toBe('');

        state.allowRecovery();
        await page.keyboard.press('Enter');
        await expect(warning).toHaveCount(0);
        await expect(page.getByTestId('task-node-step-pinned')).toBeVisible();
        await expect(page.getByTestId('task-node-step-draft')).toHaveCount(0);
        await page.getByTestId('task-node-step-pinned').click();
        await expect(page.getByTestId('task-execution-dialog')).toBeVisible();
        expect(state.draftReads()).toBe(0);
    });
}

test.describe('narrow coarse viewport', () => {
    test.use({ hasTouch: true, isMobile: true, viewport: { width: 390, height: 844 } });
    test('recorded facts stay within viewport and Retry snapshot is a touch target', async ({ page, baseURL }) => {
        const state = await seedUnavailable(page, baseURL!);
        await page.goto('/executions/exec-1');
        expect(await page.evaluate(() => matchMedia('(pointer: coarse)').matches)).toBe(true);
        const warning = page.getByTestId('execution-version-fallback-banner');
        const retry = page.getByRole('button', { name: 'Retry snapshot' });
        await expect(warning).toBeVisible();
        await expect(retry).toBeVisible();
        for (const item of [warning, retry, page.getByText('observed-attempt', { exact: true })]) {
            const box = await item.boundingBox();
            expect(box!.x).toBeGreaterThanOrEqual(0);
            expect(box!.x + box!.width).toBeLessThanOrEqual(391);
        }
        expect((await retry.boundingBox())!.height).toBeGreaterThanOrEqual(44);
        state.allowRecovery();
        await retry.tap();
        await expect(page.getByTestId('task-node-step-pinned')).toBeVisible();
        expect(state.draftReads()).toBe(0);
    });
});

test('task read failure cannot look like an empty execution', async ({ page, baseURL }) => {
    const state = await seedUnavailable(page, baseURL!, true);
    await page.goto('/executions/exec-1');
    await expect(page.getByText('Task records could not be loaded. Retry snapshot to reload the run.')).toBeVisible();
    await expect(page.getByText('No matching recorded task attempts.')).toHaveCount(0);
    await expect(page.getByTestId('execution-canvas-container')).toHaveCount(0);
    await expect(page.getByText(/synthetic-task-read-hidden/)).toHaveCount(0);
    state.allowRecovery();
    await page.getByRole('button', { name: 'Retry snapshot' }).click();
    await expect(page.getByTestId('task-node-step-pinned')).toBeVisible();
});
