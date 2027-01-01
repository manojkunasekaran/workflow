// Should read the rules before creating/updating the test files
import { test, expect } from '@playwright/test';
import type { AuthMeResponse } from '@/api/authApi';
import { E2E_DEFAULT_ORGANIZATION, setupAuthenticatedSession } from '@/test-utils/e2e/setupAuthenticatedSession';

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
        const panel = page.getByTestId('mobile-navigation-panel');
        await expect(panel).toBeVisible();
        // A modal is ready for keyboard interaction once Radix moves focus into it.
        await expect.poll(() => panel.evaluate(element => element.contains(document.activeElement))).toBe(true);
        await page.keyboard.press('Escape');
        await expect(page.getByTestId('mobile-navigation-panel')).not.toBeVisible();
        await expect(trigger).toHaveAttribute('aria-expanded', 'false');
        await expect(trigger).toBeFocused();

        // Fast keyboard interaction must also dismiss without waiting for focus.
        await trigger.press('Enter');
        await expect(panel).toBeVisible();
        await page.keyboard.press('Escape');
        await expect(panel).not.toBeVisible();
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
        const dimensions = await main.evaluate((element) => ({
            mainWidth: element.clientWidth,
            mainScrollWidth: element.scrollWidth,
            pageWidth: document.documentElement.clientWidth,
            pageScrollWidth: document.documentElement.scrollWidth,
        }));
        expect(dimensions.mainScrollWidth).toBeLessThanOrEqual(dimensions.mainWidth + 1);
        expect(dimensions.pageScrollWidth).toBeLessThanOrEqual(dimensions.pageWidth + 1);
    });

    test('member navigation never exposes the platform admin item', async ({ page }) => {
        const member: AuthMeResponse = {
            userId: 'member-e2e',
            email: 'member@workflow.local',
            displayName: 'Member',
            signInRequired: true,
            authMode: 'DEMO',
            platformAdmin: false,
            activeOrganizationId: E2E_DEFAULT_ORGANIZATION.id,
            organizations: [{ ...E2E_DEFAULT_ORGANIZATION, role: 'MEMBER' }],
        };
        await page.route('**/auth/me', (route) => route.fulfill({ json: member }));
        await page.reload();
        await page.getByTestId('mobile-navigation-trigger').click();
        await expect(page.getByTestId('nav-link-workflows')).toBeVisible();
        await expect(page.getByTestId('nav-link-audits')).toBeVisible();
        await expect(page.getByTestId('nav-link-admin')).toHaveCount(0);
    });

    test('desktop collapse preference survives mobile drawer interactions', async ({ page }) => {
        await page.setViewportSize({ width: 1024, height: 768 });
        const collapse = page.getByTestId('sidebar-collapse-btn');
        await expect(collapse).toHaveAttribute('aria-label', 'Collapse sidebar');
        await collapse.click();
        await expect(collapse).toHaveAttribute('aria-label', 'Expand sidebar');
        await page.setViewportSize({ width: 767, height: 667 });
        await page.getByTestId('mobile-navigation-trigger').click();
        await expect(collapse).toHaveAttribute('aria-label', 'Close navigation');
        await collapse.click();
        await expect(page.getByTestId('mobile-navigation-panel')).not.toBeVisible();
        await page.setViewportSize({ width: 768, height: 667 });
        await expect(collapse).toHaveAttribute('aria-label', 'Expand sidebar');
        await expect(page.getByTestId('mobile-navigation-trigger')).not.toBeVisible();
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
