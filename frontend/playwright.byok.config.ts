import { defineConfig, devices } from '@playwright/test';

// Synthetic, loopback-only browser gate. Never start the backend.
export default defineConfig({
  testMatch: '**/byok-editor.spec.ts',
  workers: 1,
  retries: 0,
  reporter: 'line',
  use: {
    baseURL: 'http://localhost:5187',
    serviceWorkers: 'block',
    ...devices['Desktop Chrome'],
  },
  webServer: {
    command: 'yarn dev --host localhost --port 5187 --strictPort',
    url: 'http://localhost:5187',
    reuseExistingServer: false,
    env: { VITE_API_URL: '/rest' },
  },
});
