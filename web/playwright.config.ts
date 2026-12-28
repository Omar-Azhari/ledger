import { defineConfig, devices } from "@playwright/test";

/**
 * End-to-end tests drive the real UI against a running API (default http://localhost:8817, see
 * docs/RUNBOOK.md). The web dev server is started here unless one is already listening.
 * Set LEDGER_WEB_URL to point at another deployment, for example the Docker Compose stack.
 */
const baseURL = process.env.LEDGER_WEB_URL ?? "http://localhost:5817";

export default defineConfig({
  testDir: "./e2e",
  fullyParallel: false,
  workers: 1,
  retries: process.env.CI ? 1 : 0,
  timeout: 60_000,
  expect: { timeout: 10_000 },
  reporter: [["list"], ["html", { open: "never", outputFolder: "playwright-report" }]],
  use: {
    baseURL,
    trace: "retain-on-failure",
    screenshot: "only-on-failure",
    timezoneId: "UTC",
    locale: "en-US",
  },
  projects: [
    { name: "chromium", use: { ...devices["Desktop Chrome"], viewport: { width: 1440, height: 900 } }, testIgnore: /screenshots\.spec/ },
    { name: "screenshots", use: { ...devices["Desktop Chrome"] }, testMatch: /screenshots\.spec/ },
  ],
  webServer: process.env.LEDGER_WEB_URL
    ? undefined
    : {
        command: "npm run dev",
        url: baseURL,
        reuseExistingServer: true,
        timeout: 60_000,
      },
});
