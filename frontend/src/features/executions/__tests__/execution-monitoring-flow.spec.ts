import { test, expect, type Page } from '@playwright/test';
import {
    buildExecution, buildHttpTask, buildTaskExecution, buildVersionDetail, buildWorkflow,
    isLiveBackendMode, setupVersioningSimulation,
} from '../../../../tests/e2e-versioning-helpers';

async function seedRun(page: Page, baseURL: string, status: 'RUNNING' | 'COMPLETED') {
    if (isLiveBackendMode()) throw new Error('Execution monitoring browser flow is synthetic only');
    const origin = new URL(baseURL).origin;
    await page.route('**/*', route => {
        const url = new URL(route.request().url());
        if (url.origin !== origin || url.pathname === '/rest' || url.pathname.startsWith('/rest/')) {
            return route.abort('blockedbyclient');
        }
        return route.continue();
    });
    const state = await setupVersioningSimulation(page);
    const tasks = [buildHttpTask('http_1', 'Recorded sample step', 'https://example.invalid')];
    await state.upsertWorkflow(buildWorkflow({ tasks, status: 'PUBLISHED', publishedVersion: 1 }), [
        buildVersionDetail('wf-1', 1, { tasks }),
    ]);
    await state.seedExecution(buildExecution({
        status,
        endTime: status === 'COMPLETED' ? '2026-12-24T11:00:05Z' : undefined,
        taskExecutionSummaries: [{ taskExecutionId: 'te-1', taskDefinitionId: 'http_1', status }],
    }), [buildTaskExecution({ status, endTime: status === 'COMPLETED' ? '2026-12-24T11:00:04Z' : undefined })]);
    return state;
}

test('active run waits for detail authorization and honestly reconnects after rejected browser SSE', async ({ page, baseURL }) => {
    await seedRun(page, baseURL!, 'RUNNING');
    const requests: Array<'detail' | 'stream'> = [];
    let released = false;
    let release!: () => void;
    const gate = new Promise<void>(resolve => { release = resolve; });
    await page.route('**/rest/executions/exec-1', async route => {
        requests.push('detail');
        if (!released) await gate;
        await route.fallback();
    });
    // Exercise actual browser EventSource handling with a synthetic server
    // rejection. No fake EventSource class and no live backend connection.
    await page.route('**/rest/executions/exec-1/stream', route => {
        requests.push('stream');
        return route.fulfill({ status: 503, body: '' });
    });
    try {
        await page.goto('/executions/exec-1', { waitUntil: 'domcontentloaded' });
        await expect.poll(() => requests.filter(kind => kind === 'detail').length).toBeGreaterThanOrEqual(1);
        await expect(page.getByText('Loading execution details', { exact: true })).toBeVisible();
        expect(requests).not.toContain('stream');
    } finally {
        released = true;
        release();
    }

    await expect(page.getByTestId('execution-canvas-container')).toBeVisible();
    const live = page.getByTestId('execution-live-status');
    await expect(live).toHaveAttribute('role', 'status');
    await expect(live).toContainText('Reconnecting');
    const header = page.locator('header').filter({ has: page.getByTestId('execution-header-title') });
    await expect(header.getByTestId('execution-status-badge')).toHaveText('Running');

    // Reconnect must independently reload authorized detail: the second
    // stream request cannot occur immediately after the first stream request.
    await expect.poll(() => requests.filter(kind => kind === 'stream').length).toBeGreaterThanOrEqual(2);
    const first = requests.indexOf('stream');
    const second = requests.indexOf('stream', first + 1);
    expect(requests.slice(first + 1, second)).toContain('detail');
    await expect(header.getByTestId('execution-status-badge')).toHaveText('Running');
    await expect(live).not.toContainText('Live updates connected');
});

async function terminalFixture(page: Page, baseURL: string) {
    await seedRun(page, baseURL, 'COMPLETED');
    let detailReads = 0;
    let streams = 0;
    await page.route('**/rest/executions/exec-1', route => {
        detailReads++;
        return route.fallback();
    });
    await page.route('**/rest/executions/exec-1/stream', route => {
        streams++;
        return route.fulfill({ status: 503, body: '' });
    });
    await page.goto('/executions/exec-1');
    const live = page.getByTestId('execution-live-status');
    await expect(live).toContainText('Recorded execution');
    await expect(page.getByText(/Last refreshed/)).toBeVisible();
    await expect(page.getByTestId('task-node-http_1')).toBeVisible();
    return { detailReads: () => detailReads, streams: () => streams };
}

test('terminal run avoids SSE and manual refresh is keyboard-operable', async ({ page, baseURL }) => {
    await page.emulateMedia({ colorScheme: 'dark', reducedMotion: 'reduce' });
    const fixture = await terminalFixture(page, baseURL!);
    const refresh = page.getByTestId('execution-header-refresh-btn');
    await refresh.focus();
    await page.keyboard.press('Shift+Tab');
    await page.keyboard.press('Tab');
    await expect(refresh).toBeFocused();
    await expect.poll(() => refresh.evaluate(element =>
        element.matches(':focus-visible') && getComputedStyle(element).boxShadow !== 'none',
    )).toBe(true);
    const before = fixture.detailReads();
    await page.keyboard.press('Enter');
    await expect.poll(fixture.detailReads).toBeGreaterThan(before);
    await expect(refresh).toBeEnabled();
    await expect(page.getByTestId('execution-live-status')).toContainText('Recorded execution');
    expect(fixture.streams()).toBe(0);
});

test.describe('narrow execution monitoring', () => {
    test.use({ hasTouch: true, isMobile: true, viewport: { width: 390, height: 844 } });

    test('recorded state and refresh stay within the viewport and support touch', async ({ page, baseURL }) => {
        const fixture = await terminalFixture(page, baseURL!);
        const live = page.getByTestId('execution-live-status');
        const refresh = page.getByTestId('execution-header-refresh-btn');
        const timestamp = page.getByText(/Last refreshed/);
        for (const locator of [live, refresh, timestamp]) {
            const box = await locator.boundingBox();
            expect(box).not.toBeNull();
            expect(box!.x).toBeGreaterThanOrEqual(0);
            expect(box!.x + box!.width).toBeLessThanOrEqual(391);
        }
        expect((await refresh.boundingBox())!.height).toBeGreaterThanOrEqual(44);
        const before = fixture.detailReads();
        await refresh.tap();
        await expect.poll(fixture.detailReads).toBeGreaterThan(before);
        await expect(live).toContainText('Recorded execution');
        expect(fixture.streams()).toBe(0);
    });
});
