import { defineConfig } from '@playwright/test';

export default defineConfig({
  testDir: './tests/e2e',
  fullyParallel: false,
  workers: 1,
  retries: 0,
  timeout: 30_000,
  use: {
    baseURL: process.env.LOREATLAS_WEB_URL ?? 'http://127.0.0.1:3000',
    browserName: 'chromium',
    launchOptions: process.env.LOREATLAS_CHROMIUM_EXECUTABLE
      ? { executablePath: process.env.LOREATLAS_CHROMIUM_EXECUTABLE }
      : {},
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure',
  },
  reporter: [['list'], ['json', { outputFile: process.env.LOREATLAS_E2E_REPORT ?? 'reports/browser-local-tests.json' }]],
});
