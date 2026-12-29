import { defineConfig } from '@playwright/test';

export default defineConfig({
  testDir: 'tests/browser',
  workers: 1,
  retries: 0,
  timeout: 30_000,
  outputDir: 'output/browser/artifacts',
  reporter: [
    ['list'],
    ['json', { outputFile: 'output/browser/results.json' }],
  ],
  use: {
    baseURL: 'http://127.0.0.1:5182',
    channel: 'chrome',
    headless: true,
    viewport: { width: 1920, height: 1080 },
    deviceScaleFactor: 1,
    locale: 'zh-CN',
    trace: 'retain-on-failure',
  },
  webServer: {
    env: {
      // Keep intercepted fixtures independent of any locally running platform.
      STUDIO_COMPAT_API_URL: '',
      VITE_STUDIO_H5_URL: 'http://127.0.0.1:5199/',
    },
    command: 'pnpm exec vite --port 5182',
    url: 'http://127.0.0.1:5182',
    reuseExistingServer: false,
    timeout: 30_000,
  },
});
