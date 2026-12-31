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
        command: 'yarn dev --host 127.0.0.1 --port 4179 --strictPort',
        url: 'http://127.0.0.1:4179/qa/quota-usage.html',
        reuseExistingServer: false,
    },
});
