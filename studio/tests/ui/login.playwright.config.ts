import { defineConfig } from '@playwright/test';
import { fileURLToPath } from 'node:url';

// 只验证登录 UI 合同，不读取环境密钥、不连接数据库；真实登录另行验证。
export default defineConfig({
  testDir: '.', testMatch: 'login-ui.spec.ts', workers: 1, retries: 0, timeout: 15000,
  outputDir: '../../output/playwright/login-20260927/artifacts',
  reporter: [['list'], ['json', { outputFile: fileURLToPath(new URL('../../output/playwright/login-20260927/results.json', import.meta.url)) }]],
  use: { baseURL: 'http://127.0.0.1:5183', channel: 'chrome', headless: true, locale: 'zh-CN', trace: 'off', screenshot: 'only-on-failure' },
  webServer: { command: 'pnpm exec vite --config apps/web/vite.config.ts --port 5183', cwd: '../..', url: 'http://127.0.0.1:5183', reuseExistingServer: false },
});
