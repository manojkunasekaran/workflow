import { expect, test, type Page } from '@playwright/test';
import { setupAuthenticatedSession, E2E_DEFAULT_ORGANIZATION } from '@/test-utils/e2e/setupAuthenticatedSession';

const providers = ['openai', 'anthropic', 'gemini', 'azure_openai', 'groq', 'mistral'];
const owned = providers.map(connectorId => ({
  id: connectorId, connectorId, name: connectorId, type: 'API_KEY',
  credentialScope: 'PERSONAL', organizationId: E2E_DEFAULT_ORGANIZATION.id, userId: 'e2e-user-id',
}));
const unavailable = [
  { ...owned[0], id: 'foreign', name: 'Foreign key', userId: 'other-user' },
  { ...owned[0], id: 'platform', name: 'Platform key', credentialScope: 'PLATFORM' },
  { ...owned[0], id: 'generic', name: 'Generic key', connectorId: undefined },
];

async function openEditor(page: Page, credentialId?: string) {
  // Register the deny fallback first. Later explicit fixtures take precedence.
  await page.route('**/*', route => {
    const url = new URL(route.request().url());
    if (url.origin !== 'http://localhost:5187' || url.pathname === '/rest' || url.pathname.startsWith('/rest/')) {
      return route.abort('blockedbyclient');
    }
    return route.continue();
  });
  await setupAuthenticatedSession(page);
  await page.route('**/rest/workflows/byok-draft', route => route.fulfill({
    json: { id: 'byok-draft', name: 'Synthetic AI workflow', tasks: [{
      taskId: 'agent_1', type: 'AGENTS_TASK', parameters: { model: 'gpt-4o', credentialId },
    }] },
  }));
  await page.route('**/rest/credentials**', route => route.fulfill({ json: [...owned, ...unavailable] }));
  await page.route('**/rest/connectors', route => route.fulfill({ json: [...providers, 'slack'].map(connectorId => ({
    connectorId, displayName: connectorId, category: 'Synthetic', authType: 'API_KEY', icon: '',
    connectionSetup: { description: 'Synthetic provider configuration', fields: [] },
  })) }));
  await page.goto('/workflows/byok-draft');
  await page.getByTestId('task-node-agent_1').click();
  await expect(page.getByTestId('task-config-dialog')).toBeVisible();
}

test('lists only eligible providers and supports keyboard selection', async ({ page }) => {
  await openEditor(page, 'openai');
  const select = page.getByRole('combobox', { name: 'Connection' });
  await expect(select).toHaveText(/^openai\s*\(Personal\)$/);
  await select.focus();
  await select.press('Enter');
  await expect(page.getByRole('option')).toHaveCount(6);
  for (const provider of providers) {
    await expect(page.getByRole('option', { name: provider + ' (Personal)', exact: true })).toBeVisible();
  }
  // Radix positions the portal and transfers focus asynchronously; wait for
  // observable keyboard focus, not a timer or merely the options being visible.
  await expect(page.getByRole('option', { name: 'openai (Personal)', exact: true })).toBeFocused();
  await page.keyboard.press('End');
  await expect(page.getByRole('option', { name: 'mistral (Personal)', exact: true })).toBeFocused();
  await page.keyboard.press('Enter');
  await expect(select).toHaveText(/^mistral\s*\(Personal\)$/);
  await expect(select).toBeFocused();
});

test('warns when a saved key is ineligible without silently replacing it', async ({ page }) => {
  await openEditor(page, 'foreign');
  await expect(page.getByText(/Replace it with an eligible AI provider connection before running this task/)).toBeVisible();
  await expect(page.getByRole('combobox', { name: 'Connection' })).toHaveAttribute('aria-invalid', 'true');
});

test('missing connection exposes required semantics', async ({ page }) => {
  await openEditor(page);
  await expect(page.getByRole('combobox', { name: 'Connection' })).toHaveAttribute('aria-required', 'true');
});

test('new connection directory only offers eligible apps by keyboard', async ({ page }) => {
  await openEditor(page);
  await page.getByText('Connection', { exact: true }).locator('..').getByRole('button', { name: 'New', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: 'Add Credential' });
  await expect(dialog).toBeVisible();
  await expect(dialog.getByRole('button', { name: /Custom Auth/ })).toHaveCount(0);
  await expect(dialog.getByRole('button', { name: /slack/ })).toHaveCount(0);
  const gemini = dialog.getByRole('button', { name: 'gemini Synthetic', exact: true });
  await expect(gemini).toBeVisible();
  await gemini.focus();
  await gemini.press('Enter');
  await expect(dialog.getByText('Synthetic provider configuration')).toBeVisible();
});
