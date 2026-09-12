import { defineConfig } from '@playwright/test';
import { loadEnvironment } from './scripts/cli';
const env=loadEnvironment(true);
const run=process.env.STUDIO_E2E_RUN??new Date().toISOString().replace(/[:.]/g,'-');process.env.STUDIO_E2E_RUN=run;
export default defineConfig({testDir:'./tests/e2e',fullyParallel:false,workers:1,retries:0,timeout:60000,expect:{timeout:15000},outputDir:`output/playwright/${run}/artifacts`,reporter:[['list'],['json',{outputFile:`output/playwright/${run}/results.json`}],['html',{outputFolder:`output/playwright/${run}/html`,open:'never'}]],use:{baseURL:env.WEB_ORIGIN,channel:'chrome',headless:true,viewport:{width:1440,height:1000},locale:'zh-CN',timezoneId:'Asia/Shanghai',trace:'off',screenshot:'off',video:'off'},webServer:{command:'pnpm test:stack',url:`${env.WEB_ORIGIN}/api/ready`,timeout:120000,reuseExistingServer:false,stdout:'pipe',stderr:'pipe',gracefulShutdown:{signal:'SIGTERM',timeout:10000}}});
