// End-to-end suite against the REAL backend in fake mode (fake GitHub + fake Claude CLI). See README.md, "Development".
import { defineConfig, devices } from 'playwright/test';

export default defineConfig({
  testDir: './e2e',
  // One server, shared state (users, runs): the specs build on each other and run in file order.
  workers: 1,
  fullyParallel: false,
  // CI only (issue #187): one retry for a one-off flake. Playwright reports a retry-pass as "flaky", and
  // scripts/flaky-report.mjs lists those in the job summary. In a serial file a retry re-runs the whole group.
  retries: process.env.CI ? 1 : 0,
  forbidOnly: !!process.env.CI,
  timeout: 90_000,
  expect: { timeout: 15_000 },
  // In CI also an HTML report (uploaded with the traces when the job fails) and a JSON report
  // (e2e-results.json, read by scripts/flaky-report.mjs for the "Flaky tests" job summary).
  reporter: process.env.CI
    ? [['list'], ['html', { open: 'never' }], ['json', { outputFile: 'e2e-results.json' }]]
    : [['list']],
  outputDir: process.env.E2E_OUTPUT_DIR ?? 'test-results',
  globalSetup: './e2e/global-setup.ts',
  use: {
    ...devices['Desktop Chrome'],
    viewport: { width: 1440, height: 900 },
    locale: 'en-GB',
    launchOptions: process.env.CHROMIUM_PATH ? { executablePath: process.env.CHROMIUM_PATH } : {},
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure',
  },
});
