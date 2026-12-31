import { defineConfig, devices } from '@playwright/test';

export default defineConfig({
    testMatch: ['**/src/features/workflow-studio/__tests__/canvas-controls.spec.ts'],
    workers: 1,
    retries: 0,
    use: {
        ...devices['Desktop Chrome'],
        baseURL: 'http://127.0.0.1:5198',
        serviceWorkers: 'block',
    },
    webServer: {
        command: 'yarn dev --host 127.0.0.1 --port 5198 --strictPort',
        url: 'http://127.0.0.1:5198',
        reuseExistingServer: false,
        env: { VITE_API_URL: '/rest' },
    },
});
