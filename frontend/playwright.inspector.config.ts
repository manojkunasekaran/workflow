import { defineConfig, devices } from '@playwright/test';

export default defineConfig({
    testMatch: ['**/src/features/executions/__tests__/task-execution-output.spec.ts'],
    workers: 1,
    retries: 0,
    use: {
        ...devices['Desktop Chrome'],
        baseURL: 'http://127.0.0.1:5196',
        serviceWorkers: 'block',
        launchOptions: { executablePath: process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE },
    },
    webServer: {
        command: 'yarn dev --host 127.0.0.1 --port 5196 --strictPort',
        url: 'http://127.0.0.1:5196',
        reuseExistingServer: false,
    },
});
