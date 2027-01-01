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
    test('execution cards keep meaningful facts within the viewport and open detail by touch', async ({ page }) => {
        await page.goto('/executions');
        expect(await page.evaluate(() => matchMedia('(pointer: coarse)').matches)).toBe(true);
        const region = page.getByRole('region', { name: 'Execution history' });
        const action = region.getByRole('link', { name: /Orders release.*View execution details/ });
        await expect(action).toBeVisible();
        await expect(region.getByRole('table')).toHaveCount(0);
        const card = page.getByTestId('execution-row-exec-1');
        await expect(card.getByText('Started', { exact: true })).toBeVisible();
        await expect(card.getByText('Duration', { exact: true })).toBeVisible();
        await expect(card.getByText('Current / failed step', { exact: true })).toBeVisible();
        const dimensions = await region.evaluate(el => ({
            clientWidth: el.clientWidth, scrollWidth: el.scrollWidth,
            viewport: window.innerWidth, x: el.getBoundingClientRect().x, right: el.getBoundingClientRect().right,
        }));
        expect(dimensions.scrollWidth).toBeLessThanOrEqual(dimensions.clientWidth + 1);
        expect(dimensions.x).toBeGreaterThanOrEqual(0);
        expect(dimensions.right).toBeLessThanOrEqual(dimensions.viewport + 1);
        const box = await action.boundingBox();
        expect(box!.width).toBeGreaterThanOrEqual(44);
        expect(box!.height).toBeGreaterThanOrEqual(44);
        expect(box!.x + box!.width).toBeLessThanOrEqual(dimensions.right + 1);
        const refresh = page.getByTestId('refresh-executions-btn');
        expect((await refresh.boundingBox())!.height).toBeGreaterThanOrEqual(44);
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


test('keyboard uses actual bounded pages, refreshes that page and changes supported chronological sort', async ({ page }) => {
    const runs = Array.from({ length: 31 }, (_, index) => {
        const start = Date.UTC(2026, 11, 24, 10, index);
        return buildExecution({
            id: `paged-${index}`, startTime: new Date(start).toISOString(),
            endTime: new Date(start + 5_000).toISOString(),
        });
    });
    const requests: Array<{ page: number; size: number; sort: string | null }> = [];
    await page.route(/\/rest\/executions\?/, route => {
        const url = new URL(route.request().url());
        const pageNumber = Number(url.searchParams.get('page') ?? '0');
        const size = Number(url.searchParams.get('size') ?? '0');
        const sort = url.searchParams.get('sort');
        requests.push({ page: pageNumber, size, sort });
        if (size !== 30 || (sort !== 'startTime,desc' && sort !== 'startTime,asc')) {
            return route.fulfill({ status: 400, json: { message: 'Unexpected history request' } });
        }
        const ordered = sort === 'startTime,desc' ? [...runs].reverse() : runs;
        return route.fulfill({ json: {
            content: ordered.slice(pageNumber * size, (pageNumber + 1) * size),
            totalElements: runs.length, totalPages: Math.ceil(runs.length / size), number: pageNumber, size,
        } });
    });
    await page.goto('/executions');
    await expect(page.getByTestId('execution-row-paged-30')).toBeVisible();
    await expect(page.getByTestId('execution-row-paged-0')).toHaveCount(0);
    await expect(page.getByTestId('execution-page-summary')).toContainText('Showing 1–30 of 31');
    const next = page.getByRole('button', { name: 'Next page' });
    await next.focus();
    await page.keyboard.press('Enter');
    await expect(page.getByTestId('execution-row-paged-0')).toBeVisible();
    await expect(page.getByTestId('execution-row-paged-30')).toHaveCount(0);
    await expect(page.getByTestId('execution-page-summary')).toContainText('Showing 31–31 of 31');
    await expect(next).toHaveAttribute('aria-disabled', 'true');
    expect(requests.at(-1)).toEqual({ page: 1, size: 30, sort: 'startTime,desc' });

    const previous = page.getByRole('button', { name: 'Previous page' });
    await previous.focus();
    await page.keyboard.press('Enter');
    await expect(page.getByTestId('execution-row-paged-30')).toBeVisible();
    await next.focus();
    await page.keyboard.press('Enter');
    await expect(page.getByTestId('execution-row-paged-0')).toBeVisible();

    const refresh = page.getByTestId('refresh-executions-btn');
    const before = requests.length;
    await refresh.focus();
    await page.keyboard.press('Enter');
    await expect.poll(() => requests.length).toBeGreaterThan(before);
    await expect(page.getByTestId('execution-row-paged-0')).toBeVisible();
    expect(requests.at(-1)).toEqual({ page: 1, size: 30, sort: 'startTime,desc' });

    await page.getByRole('combobox', { name: 'Execution order' }).selectOption('asc');
    await expect(page.getByTestId('execution-row-paged-0')).toBeVisible();
    await expect(page.getByTestId('execution-row-paged-30')).toHaveCount(0);
    await expect(page.getByTestId('execution-page-summary')).toContainText('Showing 1–30 of 31');
    expect(requests.at(-1)).toEqual({ page: 0, size: 30, sort: 'startTime,asc' });
});

test('real organization switch discards old rows and late pinned metadata even for the same workflow/version', async ({ page }) => {
    let activeOrganizationId = 'org-alpha';
    let oldVersionReads = 0;
    let releaseOldVersion!: () => void;
    const oldVersion = new Promise<void>(resolve => { releaseOldVersion = resolve; });
    const me = () => ({
        userId: 'synthetic-operator', displayName: 'Synthetic operator', signInRequired: true,
        platformAdmin: false, authMode: 'OAUTH', activeOrganizationId,
        organizations: [
            { id: 'org-alpha', name: 'Alpha workspace', role: 'MEMBER' },
            { id: 'org-beta', name: 'Beta workspace', role: 'MEMBER' },
        ],
    });
    await page.route('**/rest/auth/me', route => route.fulfill({ json: me() }));
    await page.route('**/rest/auth/session/organization', async route => {
        const request = route.request().postDataJSON() as { organizationId?: string };
        if (route.request().method() !== 'POST' || request.organizationId !== 'org-beta') return route.abort('blockedbyclient');
        activeOrganizationId = 'org-beta';
        await route.fulfill({ json: me() });
    });
    await page.route(/\/rest\/executions\?/, route => route.fulfill({ json: {
        content: [buildExecution({ id: activeOrganizationId === 'org-alpha' ? 'alpha-run' : 'beta-run' })],
        totalElements: 1, totalPages: 1, number: 0, size: 30,
    } }));
    await page.route('**/rest/workflows/wf-1/versions/1', async route => {
        const scopeAtRequest = activeOrganizationId;
        if (scopeAtRequest === 'org-alpha') {
            oldVersionReads++;
            await oldVersion;
        }
        const name = scopeAtRequest === 'org-alpha' ? 'Private alpha snapshot' : 'Current beta snapshot';
        // The real switch reloads the document, so the former request may have
        // been canceled before the synthetic response is released.
        if (scopeAtRequest === 'org-alpha') {
            try { await route.fulfill({ json: buildVersionDetail('wf-1', 1, { name }) }); }
            catch { /* old browser request canceled by scope change/reload */ }
            return;
        }
        await route.fulfill({ json: buildVersionDetail('wf-1', 1, { name }) });
    });

    try {
        await page.goto('/executions', { waitUntil: 'domcontentloaded' });
        await expect(page.getByTestId('execution-row-alpha-run')).toBeVisible();
        await expect.poll(() => oldVersionReads).toBeGreaterThanOrEqual(1);
        await page.getByRole('button', { name: 'Switch organization' }).click();
        await page.getByRole('menuitem', { name: 'Beta workspace' }).click();
        await expect(page.getByTestId('execution-row-beta-run')).toBeVisible();
        await expect(page.getByTestId('execution-workflow-name-beta-run')).toHaveText('Current beta snapshot');
        await expect(page.getByTestId('execution-row-alpha-run')).toHaveCount(0);
    } finally {
        releaseOldVersion();
    }
    await expect(page.getByText('Private alpha snapshot', { exact: true })).toHaveCount(0);
    await expect(page.getByTestId('execution-workflow-name-beta-run')).toHaveText('Current beta snapshot');
});
