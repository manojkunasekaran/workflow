import { expect, test, type Page } from '@playwright/test';

const localOrigin = 'http://127.0.0.1:4179';
const fixtureUrl = '/qa/quota-usage.html';
const blockedRequests = new WeakMap<Page, string[]>();
const pageErrors = new WeakMap<Page, string[]>();

function contrast(rgbA: string, rgbB: string): number {
    function luminance(rgb: string): number {
        const channels = rgb.match(/\d+(?:\.\d+)?/g)?.slice(0, 3).map(Number) ?? [];
        if (channels.length !== 3) throw new Error('Expected computed RGB color');
        const linear = channels.map(value => {
            const c = value / 255;
            return c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
        });
        return linear[0] * 0.2126 + linear[1] * 0.7152 + linear[2] * 0.0722;
    }
    const a = luminance(rgbA);
    const b = luminance(rgbB);
    return (Math.max(a, b) + 0.05) / (Math.min(a, b) + 0.05);
}

test.beforeEach(async ({ page }) => {
    const blocked: string[] = [];
    const errors: string[] = [];
    blockedRequests.set(page, blocked);
    pageErrors.set(page, errors);
    page.on('pageerror', error => errors.push(error.message));
    page.on('websocket', () => blocked.push('Unexpected browser WebSocket'));
    // Serve static application code only; block all externally dispatched
    // requests. The existing app stylesheet imports Google fonts, so abort that
    // expected CSS/font request too and rely on the existing local system fallback.
    await page.route('**/*', route => {
        const url = new URL(route.request().url());
        if (url.origin === localOrigin && !/^\/(?:api|rest)(?:\/|$)/.test(url.pathname)) {
            return route.continue();
        }
        if (url.hostname !== 'fonts.googleapis.com' && url.hostname !== 'fonts.gstatic.com') {
            blocked.push(url.origin + url.pathname);
        }
        return route.abort('blockedbyclient');
    });
});

test.afterEach(({ page }) => {
    expect(blockedRequests.get(page)).toEqual([]);
    expect(pageErrors.get(page)).toEqual([]);
});

test('actual rendered snapshot has exact separate pools and no editable policy', async ({ page }) => {
    await page.goto(fixtureUrl);
    const view = page.getByRole('region', { name: 'Organization execution quotas' });
    const production = view.getByRole('region', { name: 'Production pool' });
    const daily = production.getByRole('region', { name: 'Daily' });
    await expect(daily.getByText('1,200')).toBeVisible();
    const meter = daily.getByRole('meter', { name: 'Production daily quota utilization' });
    await expect(meter).toHaveJSProperty('tagName', 'METER');
    await expect(meter).toHaveJSProperty('value', 100);
    await expect(meter).toHaveAttribute('aria-valuetext', '1,200 accepted of 1,000 cap; 0 remaining; Above cap');
    await expect(view.getByRole('meter', { name: 'Test monthly quota utilization' })).toHaveCount(1);
    await expect(production.getByText('Daily window has no remaining quota.')).toBeVisible();
    await expect(daily.getByText('2026-12-31T18:30:00Z')).toBeVisible();
    await expect(view.getByText('Asia/Kolkata')).toBeVisible();
    await expect(view.getByText('42', { exact: true })).toBeVisible();
    const testDaily = view.getByRole('region', { name: 'Test pool' }).getByRole('region', { name: 'Daily' });
    await expect(testDaily.getByRole('meter')).toHaveCount(0);
    await expect(testDaily.getByText(/Earlier accepted executions remain counted/)).toBeVisible();
    await expect(view.getByText(/Current policy changes are tightening only/)).toBeVisible();
    await expect(view.getByText(/Editing is unavailable/)).toBeVisible();
    await expect(view.getByRole('textbox')).toHaveCount(0);
    await expect(view.getByRole('button')).toHaveCount(1);
    await expect(view.getByRole('button', { name: 'Refresh' })).toBeVisible();
});

for (const theme of ['light', 'dark']) {
    test(`actual Chromium ${theme} mobile layout fits long int64 counts and has visible keyboard focus`, async ({ page }) => {
        await page.setViewportSize({ width: 390, height: 844 });
        await page.goto(`${fixtureUrl}?theme=${theme}&scenario=large`);
        const view = page.getByRole('region', { name: 'Organization execution quotas' });
        await expect(view.getByText('9,007,199,254,740,993', { exact: true })).toBeVisible();
        await expect(view.getByText('9,214,364,837,600,034,814', { exact: true })).toBeVisible();
        const overflow = await page.evaluate(() => ({
            body: document.documentElement.scrollWidth - document.documentElement.clientWidth,
            dark: document.documentElement.classList.contains('dark'),
        }));
        expect(overflow.body).toBeLessThanOrEqual(1);
        expect(overflow.dark).toBe(theme === 'dark');
        const daily = view.getByRole('region', { name: 'Production pool' }).getByRole('region', { name: 'Daily' });
        const used = daily.getByText('9,007,199,254,740,993', { exact: true });
        const colors = await used.evaluate(el => {
            const card = el.closest('section')!;
            return { text: getComputedStyle(el).color, background: getComputedStyle(card).backgroundColor };
        });
        expect(contrast(colors.text, colors.background)).toBeGreaterThanOrEqual(4.5);
        const meter = daily.getByRole('meter', { name: 'Production daily quota utilization' });
        await expect(meter).toHaveJSProperty('tagName', 'METER');
        const meterRect = await meter.boundingBox();
        expect(meterRect?.height).toBeGreaterThan(0);
        const refreshBeforeFocus = view.getByRole('button', { name: 'Refresh' });
        const restingShadow = await refreshBeforeFocus.evaluate(el => getComputedStyle(el).boxShadow);
        const dropdown = page.getByRole('combobox', { name: 'Fixture scenario' });
        await dropdown.focus();
        await page.keyboard.press('Tab');
        const refresh = view.getByRole('button', { name: 'Refresh' });
        await expect(refresh).toBeFocused();
        const computed = await refresh.evaluate(button => ({
            focus: button.matches(':focus-visible'),
            shadow: getComputedStyle(button).boxShadow,
            height: button.getBoundingClientRect().height,
        }));
        expect(computed.focus).toBe(true);
        expect(computed.shadow).not.toBe('none');
        expect(computed.shadow).not.toBe(restingShadow);
        expect(computed.height).toBeGreaterThanOrEqual(44);
        const ringColors = await refresh.evaluate(el => {
            const probe = document.createElement('span');
            probe.style.color = 'hsl(var(--ring))';
            el.appendChild(probe);
            const ring = getComputedStyle(probe).color;
            probe.remove();
            return { ring, background: getComputedStyle(document.body).backgroundColor };
        });
        expect(contrast(ringColors.ring, ringColors.background)).toBeGreaterThanOrEqual(3);
        await page.keyboard.press('Enter');
        await expect(page.getByText('Fixture refresh count: 1')).toBeVisible();
    });
}

test('state transitions remove stale data and disabled/denied controls', async ({ page }) => {
    await page.goto(fixtureUrl);
    const select = page.getByRole('combobox', { name: 'Fixture scenario' });
    await expect(page.getByRole('region', { name: 'Production pool' })).toBeVisible();
    await select.selectOption('loading');
    await expect(page.getByRole('status')).toHaveText(/Loading quota snapshot/);
    await expect(page.getByRole('button', { name: 'Refresh' })).toBeDisabled();
    await expect(page.getByRole('meter')).toHaveCount(0);
    await select.selectOption('denied');
    await expect(page.getByText('Permission required')).toBeVisible();
    await expect(page.getByRole('button')).toHaveCount(0);
    await expect(page.getByText('42', { exact: true })).toHaveCount(0);
    await select.selectOption('empty');
    await expect(page.getByText('No quota snapshot')).toBeVisible();
    await expect(page.getByRole('region', { name: 'Production pool' })).toHaveCount(0);
});

test('malformed snapshot and unavailable state show generic retry, never raw details', async ({ page }) => {
    await page.goto(`${fixtureUrl}?scenario=malformed`);
    await expect(page.getByRole('alert')).toContainText('Quota snapshot unavailable');
    await expect(page.getByText('synthetic-invalid-zone')).toHaveCount(0);
    await expect(page.getByRole('meter')).toHaveCount(0);
    await page.getByRole('combobox', { name: 'Fixture scenario' }).focus();
    await page.keyboard.press('Tab');
    await expect(page.getByRole('button', { name: 'Retry' })).toBeFocused();
    await page.keyboard.press('Enter');
    await expect(page.getByText('Fixture refresh count: 1')).toBeVisible();
    await page.getByRole('combobox', { name: 'Fixture scenario' }).selectOption('unavailable');
    await expect(page.getByRole('alert')).toContainText('Current usage and limits could not be verified');
    await expect(page.getByRole('meter')).toHaveCount(0);
});

test('DST calendar boundary is displayed in named local zone and server UTC, not recomputed', async ({ page }) => {
    await page.goto(`${fixtureUrl}?scenario=dst`);
    await expect(page.getByText('America/New_York')).toBeVisible();
    const daily = page.getByRole('region', { name: 'Production pool' }).getByRole('region', { name: 'Daily' });
    await expect(daily.getByText('Mar 9, 2026, 00:00:00 EDT')).toBeVisible();
    await expect(daily.getByText('2026-03-09T04:00:00Z')).toBeVisible();
});
