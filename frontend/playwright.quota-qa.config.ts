import { defineConfig, devices } from '@playwright/test';

export default defineConfig({
    testDir: './qa',
    testMatch: '**/quota-usage.spec.ts',
    fullyParallel: false,
    forbidOnly: true,
    retries: 0,
    workers: 1,
    reporter: [['line'], ['junit', { outputFile: 'test-results/quota-qa.xml' }]],
    use: {
        ...devices['Desktop Chrome'],
        baseURL: 'http://127.0.0.1:4179',
        serviceWorkers: 'block',
        trace: 'retain-on-failure',
    },
    webServer: {
        command: 'yarn vite build --config vite.quota-qa.config.ts && yarn vite preview --config vite.quota-qa.config.ts',
        timeout: 60_000,
        url: 'http://127.0.0.1:4179/qa/quota-usage.html',
        reuseExistingServer: false,
    },
});
