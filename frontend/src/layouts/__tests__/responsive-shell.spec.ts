// Should read the rules before creating/updating the test files
import { test, expect } from '@playwright/test';
import { setupAuthenticatedSession } from '@/test-utils/e2e/setupAuthenticatedSession';

test.describe('Responsive app shell', () => {
    test.beforeEach(async ({ page }) => {
        await setupAuthenticatedSession(page);
        await page.route('**/rest/workflows', (route) => route.fulfill({ json: [] }));
        await page.route('**/rest/audits*', (route) => route.fulfill({
            json: { content: [], totalElements: 0, totalPages: 0, number: 0, size: 20 },
        }));
        await page.setViewportSize({ width: 375, height: 667 });
        await page.goto('/');
    });

    test('mobile navigation exposes a labeled trigger and preserves audit route access', async ({ page }) => {
        const trigger = page.getByTestId('mobile-navigation-trigger');
        await expect(trigger).toBeVisible();
        await expect(trigger).toHaveAccessibleName('Open navigation');
        await expect(trigger).toHaveAttribute('aria-expanded', 'false');
        await trigger.click();
        await expect(page.getByTestId('mobile-navigation-panel')).toBeVisible();
        await expect(trigger).toHaveAttribute('aria-expanded', 'true');
        await expect(page.getByTestId('nav-link-audits')).toBeVisible();
        await page.getByTestId('nav-link-audits').click();
        await expect(page).toHaveURL(/\/audits$/);
        await expect(page.getByTestId('mobile-navigation-panel')).not.toBeVisible();
        await expect(trigger).toBeFocused();
        await trigger.click();
        await expect(page.getByTestId('nav-link-audits')).toHaveAttribute('aria-current', 'page');
        await page.getByTestId('sidebar-collapse-btn').click();
        await expect(page.getByTestId('mobile-navigation-panel')).not.toBeVisible();
    });

    test('Escape dismisses mobile navigation and returns focus to its trigger', async ({ page }) => {
        const trigger = page.getByTestId('mobile-navigation-trigger');
        await trigger.focus();
        await trigger.press('Enter');
        await expect(page.getByTestId('mobile-navigation-panel')).toBeVisible();
        await page.keyboard.press('Escape');
        await expect(page.getByTestId('mobile-navigation-panel')).not.toBeVisible();
        await expect(trigger).toHaveAttribute('aria-expanded', 'false');
        await expect(trigger).toBeFocused();
    });

    test('shared audit header retains its actions at a narrow viewport', async ({ page }) => {
        await page.setViewportSize({ width: 320, height: 568 });
        await page.goto('/audits');
        const main = page.getByTestId('app-layout-main');
        const heading = page.getByTestId('audits-page-heading');
        const refresh = page.getByTestId('audits-refresh-btn');
        await expect(heading).toBeVisible();
        await expect(refresh).toBeVisible();
        const mainBounds = await main.boundingBox();
        const refreshBounds = await refresh.boundingBox();
        expect(mainBounds).not.toBeNull();
        expect(refreshBounds).not.toBeNull();
        expect(refreshBounds!.x).toBeGreaterThanOrEqual(mainBounds!.x);
        expect(refreshBounds!.x + refreshBounds!.width).toBeLessThanOrEqual(
            mainBounds!.x + mainBounds!.width + 1,
        );
    });

    test('transitioning to tablet width closes the drawer without reopening it on return', async ({ page }) => {
        const trigger = page.getByTestId('mobile-navigation-trigger');
        await trigger.click();
        await expect(page.getByTestId('mobile-navigation-panel')).toBeVisible();
        await page.setViewportSize({ width: 1024, height: 768 });
        await expect(trigger).not.toBeVisible();
        await expect(page.getByTestId('mobile-navigation-panel')).not.toBeVisible();
        await expect(page.getByTestId('nav-link-workflows')).toBeVisible();
        await expect(page.getByTestId('app-layout-main')).toBeVisible();
        await page.setViewportSize({ width: 375, height: 667 });
        await expect(trigger).toBeVisible();
        await expect(trigger).toHaveAttribute('aria-expanded', 'false');
        await expect(page.getByTestId('mobile-navigation-panel')).not.toBeVisible();
    });
});
