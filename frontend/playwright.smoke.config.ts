import { defineConfig } from '@playwright/test';
import baseConfig from './playwright.config';

// Selected tests use setupAuthenticatedSession and scenario-specific API mocks.
// In smoke mode that helper denies requests outside the local Vite server and
// denies any unmocked REST request, rather than reaching a live backend.
export default defineConfig({
    ...baseConfig,
    metadata: { ...baseConfig.metadata, wapBrowserSmoke: true },
    testMatch: [
        '**/src/layouts/__tests__/responsive-shell.spec.ts',
        '**/src/features/workflows/__tests__/workflow-list-badges.spec.ts',
        '**/src/features/audits/__tests__/audits-navigation.spec.ts',
        '**/src/features/workflow-studio/__tests__/studio-catalog-flow.spec.ts',
        '**/src/features/executions/__tests__/execution-monitoring-flow.spec.ts',
        '**/src/features/executions/__tests__/execution-list-quality.spec.ts',
    ],
    retries: 0,
    reporter: [['line'], ['html', { open: 'never' }]],
    use: {
        ...baseConfig.use,
        trace: 'retain-on-failure',
        screenshot: 'only-on-failure',
        serviceWorkers: 'block',
    },
    webServer: {
        // Bind test-only server to loopback, never expose synthetic fixtures on LAN.
        command: 'yarn dev --host localhost',
        url: 'http://localhost:5173',
        // Always own the test server; do not reuse an unknown local server.
        reuseExistingServer: false,
        env: { VITE_API_URL: '/rest' },
    },
});
