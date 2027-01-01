import { test, expect, type Page } from '@playwright/test';
import {
    buildWorkflow, isLiveBackendMode, setupVersioningSimulation,
} from '../../../../tests/e2e-versioning-helpers';

async function seedStudio(page: Page, baseURL: string) {
    if (isLiveBackendMode()) throw new Error('Studio catalog browser flow is synthetic only');
    const origin = new URL(baseURL).origin;
    // The versioning helper installs more-specific synthetic REST routes over
    // this deny-by-default fallback. No unknown API or asset host is contacted.
    await page.route('**/*', route => {
        const url = new URL(route.request().url());
        if (url.origin !== origin || url.pathname === '/rest' || url.pathname.startsWith('/rest/')) {
            return route.abort('blockedbyclient');
        }
        return route.continue();
    });
    const state = await setupVersioningSimulation(page);
    await state.upsertWorkflow(buildWorkflow({ name: 'Catalog flow fixture', tasks: [] }));
    return state;
}

for (const colorScheme of ['light', 'dark'] as const) {
    test(`[${colorScheme}] keyboard catalog browse, Escape focus restore and wired Wait task save`, async ({ page, baseURL }) => {
        await page.emulateMedia({ colorScheme, reducedMotion: 'reduce' });
        const state = await seedStudio(page, baseURL!);
        let recovered = colorScheme === 'dark';
        if (!recovered) {
            await page.route('**/rest/connectors', route => route.request().method() === 'GET'
                ? recovered ? route.fulfill({ json: [] }) : route.fulfill({ status: 503 })
                : route.abort('blockedbyclient'));
        }
        await page.goto('/workflows/wf-1');
        const canvas = page.getByTestId('studio-canvas-container');
        await expect(canvas).toBeVisible();
        await expect(page.getByTestId('workflow-name-input')).toHaveValue('Catalog flow fixture');

        const opener = page.getByRole('button', { name: 'Open task catalog' });
        await opener.focus();
        await page.keyboard.press('Enter');
        const panel = page.getByRole('complementary', { name: 'Task catalog' });
        const search = panel.getByRole('searchbox', { name: 'Search tasks' });
        await expect(panel).toBeVisible();
        await expect(search).toBeFocused();
        await expect.poll(() => search.evaluate(element => {
            const style = getComputedStyle(element);
            return element.matches(':focus-visible') && style.boxShadow !== 'none';
        })).toBe(true);
        if (colorScheme === 'light') {
            const error = panel.getByRole('alert');
            await expect(error).toContainText('Apps unavailable');
            const retry = error.getByRole('button', { name: 'Retry' });
            await retry.focus();
            recovered = true;
            await page.keyboard.press('Enter');
            await expect(panel.getByRole('button', { name: 'Close task catalog' })).toBeFocused();
            await page.keyboard.press('Tab');
            await expect(search).toBeFocused();
            await expect(error).toHaveCount(0);
        }
        await search.fill('Wait');
        const browseWait = panel.getByTestId('catalog-item-WAIT');
        await expect(browseWait).toBeVisible();
        await expect(browseWait).toHaveJSProperty('tagName', 'DIV');
        await expect(browseWait).toHaveAttribute('draggable', 'true');
        await expect(panel.getByRole('button', { name: 'Wait', exact: true })).toHaveCount(0);
        await expect(panel.getByText(/use an Add task control/i)).toBeVisible();
        await expect(panel.getByTestId('catalog-item-HTTP_TASK')).toHaveCount(0);

        await page.keyboard.press('Escape');
        await expect(panel).toHaveCount(0);
        await expect(opener).toBeFocused();

        // Empty workflow exposes the real start-node Add task control. In this
        // mode the same catalog row is a keyboard-operable wired add button.
        const addTask = canvas.getByRole('button', { name: 'Add task', exact: true });
        await expect(addTask).toBeVisible();
        await addTask.focus();
        await page.keyboard.press('Enter');
        await expect(search).toBeFocused();
        await search.fill('Wait');
        const addWait = panel.getByRole('button', { name: 'Wait', exact: true });
        await expect(addWait).toBeEnabled();
        await addWait.focus();
        await page.keyboard.press('Enter');
        const dialog = page.getByTestId('task-config-dialog');
        await expect(dialog).toBeVisible();
        const stepName = dialog.getByLabel('Step name', { exact: true });
        await expect(stepName).toBeFocused();
        await stepName.fill('Pause before next step');
        await expect(stepName).toBeFocused();
        const close = dialog.getByRole('button', { name: 'Close', exact: true });
        await close.focus();
        await page.keyboard.press('Enter');
        await expect(dialog).toHaveCount(0);
        await expect(canvas.getByText('Pause before next step', { exact: true })).toBeVisible();

        // The simulator observes the real Studio Save request, rather than
        // just assuming that a visible catalog item created a persisted task.
        const save = page.getByTestId('save-workflow-btn');
        await expect(save).toBeEnabled();
        await save.focus();
        await page.keyboard.press('Enter');
        await expect.poll(() => {
            const workflow = state.workflows.get('wf-1');
            const task = workflow?.tasks.find(candidate => candidate.type === 'WAIT');
            return task ? workflow?.layout?.[task.taskId]?.displayName : null;
        }).toBe('Pause before next step');
        await expect(page.getByTestId('unsaved-badge')).toHaveCount(0);

        // Ordinary pointer-driven canvas inspection must not gain the new
        // keyboard-insertion autofocus behavior.
        if (colorScheme === 'light') {
            await canvas.getByText('Pause before next step', { exact: true }).click();
            await expect(dialog).toBeVisible();
            await expect(stepName).not.toBeFocused();
            await close.click();
        }
    });
}

test.describe('narrow touch catalog', () => {
    test.use({ hasTouch: true, isMobile: true, viewport: { width: 390, height: 844 } });

    test('panel fits viewport, retains built-ins during app failure and retries using touch', async ({ page, baseURL }) => {
        await seedStudio(page, baseURL!);
        let recovered = false;
        await page.route('**/rest/connectors', route => route.request().method() === 'GET'
            ? recovered
                ? route.fulfill({ json: [{
                    connectorId: 'sample-app', displayName: 'Sample app', icon: '', category: 'Test',
                    baseUrl: 'https://example.invalid', authType: 'NONE', actions: [], taskType: 'CONNECTOR_TASK',
                }] })
                : route.fulfill({ status: 503, json: { message: 'synthetic private app error' } })
            : route.abort('blockedbyclient'));
        await page.goto('/workflows/wf-1');
        const opener = page.getByRole('button', { name: 'Open task catalog' });
        await expect(opener).toBeVisible();
        const openerBox = await opener.boundingBox();
        expect(openerBox).not.toBeNull();
        expect(openerBox!.width).toBeGreaterThanOrEqual(44);
        expect(openerBox!.height).toBeGreaterThanOrEqual(44);
        await opener.tap();
        const panel = page.getByRole('complementary', { name: 'Task catalog' });
        const search = panel.getByRole('searchbox', { name: 'Search tasks' });
        const close = panel.getByRole('button', { name: 'Close task catalog' });
        const error = panel.getByRole('alert');
        await expect(error).toContainText('Apps unavailable');
        await expect(panel.getByText('synthetic private app error', { exact: true })).toHaveCount(0);
        await expect(panel.getByTestId('catalog-item-WAIT')).toBeVisible();

        for (const locator of [panel, search, close]) {
            const box = await locator.boundingBox();
            expect(box).not.toBeNull();
            expect(box!.x).toBeGreaterThanOrEqual(0);
            expect(box!.x + box!.width).toBeLessThanOrEqual(391);
        }
        expect((await search.boundingBox())!.height).toBeGreaterThanOrEqual(44);
        expect((await close.boundingBox())!.height).toBeGreaterThanOrEqual(44);
        expect((await close.boundingBox())!.width).toBeGreaterThanOrEqual(44);

        const retry = error.getByRole('button', { name: 'Retry' });
        const retryBox = await retry.boundingBox();
        expect(retryBox).not.toBeNull();
        expect(retryBox!.width).toBeGreaterThanOrEqual(44);
        expect(retryBox!.height).toBeGreaterThanOrEqual(44);
        recovered = true;
        await retry.tap();
        await expect(panel.getByTestId('catalog-item-connector-sample-app')).toContainText('Sample app');
        await expect(error).toHaveCount(0);
        await close.tap();
        await expect(panel).toHaveCount(0);
        await expect(opener).toBeVisible();
    });
});
