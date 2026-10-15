import { defineConfig } from '@playwright/test';
import { fileURLToPath } from 'node:url';

// 隔离前端交互验证：全部 API 由测试 fixture 拦截，不连接数据库或厂商。
export default defineConfig({
  testDir:'.',testMatch:'studio-shell.spec.ts',fullyParallel:false,workers:1,retries:0,timeout:30000,
  outputDir:'../../output/playwright/studio-ui-20260927/artifacts',
  reporter:[['list'],['json',{outputFile:fileURLToPath(new URL('../../output/playwright/studio-ui-20260927/results.json',import.meta.url))}]],
  use:{baseURL:'http://127.0.0.1:5182',channel:'chrome',headless:true,viewport:{width:1440,height:900},locale:'zh-CN',trace:'retain-on-failure',screenshot:'only-on-failure'},
  webServer:{command:'pnpm exec vite --config apps/web/vite.config.ts --port 5182',cwd:'../..',url:'http://127.0.0.1:5182',reuseExistingServer:false,timeout:60000},
});
