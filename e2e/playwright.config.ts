import { defineConfig, devices } from '@playwright/test';

/** Which of the two installations in compose.yaml is running. run.mjs sets it. */
const installation = process.env.E2E_INSTALLATION;
if (installation !== 'accounts' && installation !== 'demo') throw new Error('Start the tests with "npm test", which starts KaiPay first.');

export default defineConfig({
  testDir: `./tests/${installation}`,
  outputDir: `./results/${installation}/tests`,
  // Every test has its own users, merchant and visitor address, so any two can run at the same time.
  fullyParallel: true,
  workers: 2,
  // A test that passes only the second time has failed.
  retries: 0,
  forbidOnly: !!process.env.CI,
  timeout: 60_000,
  expect: { timeout: 15_000 },
  reporter: process.env.CI ? [['list'], ['github']] : 'list',
  use: {
    baseURL: installation === 'demo' ? 'https://localhost:28282' : 'http://localhost:28280',
    // The demo installation has a certificate that only this run knows.
    ignoreHTTPSErrors: installation === 'demo',
    actionTimeout: 15_000,
    navigationTimeout: 15_000,
    screenshot: 'only-on-failure',
    // Playwright's own traces would contain passwords and session cookies. support.ts makes others.
    trace: 'off',
  },
  projects: [
    { name: 'chromium', use: devices['Desktop Chrome'] },
    { name: 'firefox', use: devices['Desktop Firefox'], grep: /@every-browser/ },
    { name: 'webkit', use: devices['Desktop Safari'], grep: /@every-browser/ },
  ],
});
