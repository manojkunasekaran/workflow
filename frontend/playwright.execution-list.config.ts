import { defineConfig, devices } from '@playwright/test';

export default defineConfig({
    testMatch: ['**/src/features/executions/__tests__/execution-list-quality.spec.ts'],
    workers: 1,
    retries: 0,
    use: {
        ...devices['Desktop Chrome'],
        baseURL: 'http://127.0.0.1:5199',
        serviceWorkers: 'block',
    },
    webServer: {
        command: 'yarn dev --host 127.0.0.1 --port 5199 --strictPort',
        url: 'http://127.0.0.1:5199',
        reuseExistingServer: false,
        env: { VITE_API_URL: '/rest' },
    },
});
