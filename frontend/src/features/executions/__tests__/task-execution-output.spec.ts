// Should read the rules before creating/updating the test files
import { test, expect } from '@playwright/test';
import { buildExecution, buildHttpTask, buildTaskExecution, buildVersionDetail, buildWorkflow, isLiveBackendMode, setupVersioningSimulation } from '../../../../tests/e2e-versioning-helpers';

const output = { rows: Array.from({ length: 40 }, (_, index) => ({ index, result: 'Synthetic result' })) };

test.beforeEach(async ({ page, baseURL }) => {
    if (isLiveBackendMode()) throw new Error('Inspector regression is synthetic only');
    const origin = new URL(baseURL!).origin;
    await page.route('**/*', (route) => {
        const url = new URL(route.request().url());
        if (url.origin !== origin || url.pathname === '/rest' || url.pathname.startsWith('/rest/')) {
            return route.abort('blockedbyclient');
        }
        return route.continue();
    });
    const state = await setupVersioningSimulation(page);
    const tasks = [buildHttpTask('http_1', 'Fetch sample', 'https://example.invalid')];
    const version = buildVersionDetail('wf-1', 1, { name: 'Inspection sample', tasks });
    await state.upsertWorkflow(buildWorkflow({ id: 'wf-1', name: 'Inspection sample', status: 'PUBLISHED', publishedVersion: 1, tasks }), [version]);
    await state.seedExecution(buildExecution(), [buildTaskExecution({ executionData: output })]);
});

for (const colorScheme of ['light', 'dark'] as const) {
    test(`[${colorScheme}] output disclosure, copy feedback and keyboard scrolling`, async ({ page }) => {
        await page.emulateMedia({ colorScheme });
        await page.addInitScript(() => {
            Object.defineProperty(navigator, 'clipboard', {
                configurable: true,
                value: { writeText: async () => { throw new Error('synthetic denied clipboard'); } },
            });
        });
        await page.goto('/executions/exec-1');
        await page.getByTestId('task-node-http_1').click();
        const toggle = page.getByTestId('execution-output-toggle');
        const region = page.getByTestId('execution-output-region');
        const copy = page.getByTestId('execution-output-copy');
        await expect(region).toBeVisible();
        await toggle.focus();
        await page.keyboard.press('Enter');
        await expect(toggle).toHaveAttribute('aria-expanded', 'false');
        await expect(region).toBeHidden();
        await page.keyboard.press('Space');
        await expect(toggle).toHaveAttribute('aria-expanded', 'true');
        await expect(region).toBeVisible();
        await page.keyboard.press('Tab');
        await expect(copy).toBeFocused();
        await page.keyboard.press('Enter');
        await expect(page.getByTestId('execution-output-status')).toContainText('Could not copy.');
        await page.keyboard.press('Tab');
        await expect(region).toBeFocused();
        await page.keyboard.press('End');
        await expect.poll(() => region.evaluate(element => element.scrollTop)).toBeGreaterThan(0);
        const boxes = await Promise.all([copy.boundingBox(), region.boundingBox()]);
        expect(boxes[0]!.y + boxes[0]!.height).toBeLessThanOrEqual(boxes[1]!.y + 0.5);
    });
}
