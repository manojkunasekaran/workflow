import { defineConfig, devices } from '@playwright/test';

export default defineConfig({
    testDir: './qa',
    testMatch: '**/ai-proposal.spec.ts',
    fullyParallel: false,
    forbidOnly: true,
    retries: 0,
    workers: 1,
    reporter: [['line'], ['junit', { outputFile: 'test-results/ai-proposal-qa.xml' }]],
    use: {
        ...devices['Desktop Chrome'],
        baseURL: 'http://127.0.0.1:4183',
        serviceWorkers: 'block',
        trace: 'retain-on-failure',
    },
    webServer: {
        command: 'yarn vite build --config vite.ai-proposal-qa.config.ts && yarn vite preview --config vite.ai-proposal-qa.config.ts',
        timeout: 60_000,
        url: 'http://127.0.0.1:4183/qa/ai-proposal.html',
        reuseExistingServer: false,
    },
});
