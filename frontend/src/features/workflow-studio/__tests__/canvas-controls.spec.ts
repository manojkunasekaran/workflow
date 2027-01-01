// Should read the rules before creating/updating the test files
import { test, expect } from '@playwright/test';
import { buildExecution, buildHttpTask, buildTaskExecution, buildVersionDetail, buildWorkflow, isLiveBackendMode, setupVersioningSimulation } from '../../../../tests/e2e-versioning-helpers';

test.beforeEach(async ({ page, baseURL }) => {
    if (isLiveBackendMode()) throw new Error('Canvas controls regression is synthetic only');
    const origin = new URL(baseURL!).origin;
    await page.route('**/*', (route) => {
        const url = new URL(route.request().url());
        if (url.origin !== origin || url.pathname === '/rest' || url.pathname.startsWith('/rest/')) return route.abort('blockedbyclient');
        return route.continue();
    });
    const state = await setupVersioningSimulation(page);
    const tasks = [buildHttpTask('http_1', 'Fetch sample', 'https://example.invalid')];
    await state.upsertWorkflow(buildWorkflow({ tasks, status: 'PUBLISHED', publishedVersion: 1 }), [
        buildVersionDetail('wf-1', 1, { tasks }),
    ]);
    await state.seedExecution(buildExecution(), [buildTaskExecution()]);
});

for (const colorScheme of ['light', 'dark'] as const) {
    test(`[${colorScheme}] design controls have visible keyboard focus and zoom`, async ({ page }) => {
        await page.emulateMedia({ colorScheme });
        await page.goto('/workflows/wf-1');
        const group = page.getByRole('group', { name: 'Canvas controls' });
        const zoom = group.getByRole('button', { name: 'Zoom in', exact: true });
        await expect(zoom).toBeVisible();
        await expect(group.getByRole('button')).toHaveCount(6);
        await expect(group.getByRole('button', { name: 'Undo', exact: true })).toBeDisabled();
        const zoomOut = group.getByRole('button', { name: 'Zoom out', exact: true });
        const unfocusedShadow = await zoomOut.evaluate(el => getComputedStyle(el).boxShadow);
        await zoom.focus();
        await page.keyboard.press('Tab');
        await expect(zoomOut).toBeFocused();
        await expect.poll(() => zoomOut.evaluate((el) => {
            const style = getComputedStyle(el);
            const ring = style.boxShadow.match(/(rgb\([^)]+\)) 0px 0px 0px 4px/)?.[1];
            return el.matches(':focus-visible') && ring && ring !== style.backgroundColor ? style.boxShadow : '';
        })).not.toBe('');
        expect(await zoomOut.evaluate(el => getComputedStyle(el).boxShadow)).not.toBe(unfocusedShadow);
        const viewport = page.locator('.react-flow__viewport').first();
        const before = await viewport.evaluate(el => new DOMMatrixReadOnly(getComputedStyle(el).transform).a);
        await page.keyboard.press('Enter');
        await expect.poll(() => viewport.evaluate(el => new DOMMatrixReadOnly(getComputedStyle(el).transform).a)).toBeLessThan(before);
        await expect(zoomOut).toBeFocused();

        // Constrain only the real canvas, representing a narrow split panel;
        // each native control remains within its container on wrapping.
        const flow = page.locator('.react-flow').first();
        await flow.evaluate(el => { (el as HTMLElement).style.width = '190px'; });
        const bounds = await flow.boundingBox();
        expect(bounds).not.toBeNull();
        await expect.poll(async () => {
            const box = await group.boundingBox();
            return box != null && box.x >= bounds!.x && box.x + box.width <= bounds!.x + bounds!.width + 1 && box.height > 50;
        }).toBe(true);
    });

    test(`[${colorScheme}] execution canvas controls never expose editing actions`, async ({ page }) => {
        await page.emulateMedia({ colorScheme });
        await page.goto('/executions/exec-1');
        const group = page.getByRole('group', { name: 'Canvas controls' });
        await expect(group.getByRole('button')).toHaveCount(3);
        await expect(group.getByRole('button', { name: 'Fit view' })).toBeVisible();
        await expect(group.getByRole('button', { name: 'Undo', exact: true })).toHaveCount(0);
    });
}

test.describe('coarse pointer controls', () => {
    test.use({ hasTouch: true, isMobile: true, viewport: { width: 390, height: 844 } });
    test('execution canvas exposes 44px touch targets', async ({ page }) => {
        await page.goto('/executions/exec-1');
        expect(await page.evaluate(() => matchMedia('(pointer: coarse)').matches)).toBe(true);
        const group = page.getByRole('group', { name: 'Canvas controls' });
        const buttons = group.getByRole('button');
        await expect(buttons).toHaveCount(3);
        for (const button of await buttons.all()) {
            await expect(button).toBeVisible();
            const box = await button.boundingBox();
            expect(box).not.toBeNull();
            expect(box!.width).toBeGreaterThanOrEqual(44);
            expect(box!.height).toBeGreaterThanOrEqual(44);
        }
    });
});
