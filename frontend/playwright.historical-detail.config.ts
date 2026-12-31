import { defineConfig, devices } from '@playwright/test';

export default defineConfig({
    testMatch: [
        '**/src/features/executions/__tests__/historical-execution-detail.spec.ts',
        '**/src/features/executions/__tests__/versioned-executions.spec.ts',
        '**/tests/e2e-versioning-executions.spec.ts',
    ],
    workers: 1,
    retries: 0,
    use: {
        ...devices['Desktop Chrome'],
        baseURL: 'http://127.0.0.1:5200',
        serviceWorkers: 'block',
    },
    webServer: {
        command: 'yarn dev --host 127.0.0.1 --port 5200 --strictPort',
        url: 'http://127.0.0.1:5200',
        reuseExistingServer: false,
        env: { VITE_API_URL: '/rest' },
    },
});
