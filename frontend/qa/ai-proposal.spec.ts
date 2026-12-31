import { expect, test, type Page } from '@playwright/test';

const localOrigin = 'http://127.0.0.1:4183';
const fixtureUrl = '/qa/ai-proposal.html';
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


test('read-only candidate renders ordered steps and explicit missing input', async ({ page }) => {
    await page.goto(fixtureUrl);
    const panel = page.getByRole('region', { name: 'AI workflow proposal' });
    await expect(panel.getByRole('listitem')).toHaveCount(2);
    await expect(panel.getByText('Human input required')).toBeVisible();
    await expect(panel.getByText('1.5 s')).toBeVisible();
    await expect(panel.getByRole('button')).toHaveCount(0);
    await expect(panel.getByRole('textbox')).toHaveCount(0);
    await expect(panel.getByText('Authoring is not connected.')).toBeVisible();
});

for (const theme of ['light', 'dark']) {
    test(`390px ${theme}: readable text and native keyboard review disclosures`, async ({ page }) => {
        await page.setViewportSize({ width: 390, height: 844 });
        await page.goto(`${fixtureUrl}?theme=${theme}`);
        const panel = page.getByRole('region', { name: 'AI workflow proposal' });
        const first = panel.getByText('Review notes for step 1');
        const colors = await panel.getByText('Human input required').evaluate(el => ({
            text: getComputedStyle(el).color, bg: getComputedStyle(el.closest('li')!).backgroundColor,
        }));
        expect(contrast(colors.text, colors.bg)).toBeGreaterThanOrEqual(4.5);
        expect(await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)).toBeLessThanOrEqual(1);
        await page.getByRole('combobox', { name: 'QA-only fixture' }).focus();
        await page.keyboard.press('Tab');
        await expect(first).toBeFocused();
        const focus = await first.evaluate(el => ({
            visible: el.matches(':focus-visible'), style: getComputedStyle(el).outlineStyle,
            width: Number.parseFloat(getComputedStyle(el).outlineWidth), color: getComputedStyle(el).outlineColor,
            bg: getComputedStyle(el.closest('li')!).backgroundColor, height: el.getBoundingClientRect().height,
        }));
        expect(focus.visible).toBe(true);
        expect(focus.style).not.toBe('none');
        expect(focus.width).toBeGreaterThanOrEqual(2);
        expect(focus.height).toBeGreaterThanOrEqual(44);
        expect(contrast(focus.color, focus.bg)).toBeGreaterThanOrEqual(3);
        await page.keyboard.press('Enter');
        await expect(panel.getByText(/Confirm this delay/)).toBeVisible();
        await page.keyboard.press('Enter');
        await expect(panel.getByText(/Confirm this delay/)).toBeHidden();
        await page.keyboard.press('Tab');
        await expect(panel.getByText('Review notes for step 2')).toBeFocused();
        await page.keyboard.press('Space');
        await expect(panel.getByText(/An authorized editor must configure/)).toBeVisible();
    });
}

test('state changes remove stale data and do not disclose rejected fields', async ({ page }) => {
    await page.goto(fixtureUrl);
    const select = page.getByRole('combobox', { name: 'QA-only fixture' });
    await expect(page.getByRole('listitem')).toHaveCount(2);
    await select.selectOption('invalid');
    await expect(page.getByRole('alert')).toContainText('Proposal unavailable');
    await expect(page.getByText('synthetic-private-value')).toHaveCount(0);
    await expect(page.getByRole('listitem')).toHaveCount(0);
    await select.selectOption('denied');
    await expect(page.getByRole('status')).toContainText('Permission required');
    await select.selectOption('loading');
    await expect(page.getByRole('status')).toContainText('Waiting for a verified proposal');
    await select.selectOption('empty');
    await expect(page.getByRole('status')).toContainText('No verified proposal');
    await expect(page.getByRole('listitem')).toHaveCount(0);
});
