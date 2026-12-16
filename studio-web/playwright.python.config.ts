import {defineConfig} from '@playwright/test';

// Run only from LocalPythonGatewayIT. No reuse of a shared workbench preview or its login.
const baseURL = 'http://127.0.0.1:5597';
export default defineConfig({
  testDir:'tests/browser',
  testMatch:'agent-python-gateway.spec.ts',
  outputDir:'output/runs/agent-python-ui/gateway-artifacts',
  reporter:'list', workers:1, retries:0, timeout:130_000,
  use:{baseURL, channel:'chrome', locale:'zh-CN', headless:true, trace:'off',
    viewport:{width:1440,height:900}, deviceScaleFactor:1},
  webServer:{
    command:'node node_modules/vite/bin/vite.js preview --outDir output/runs/agent-python-ui/gateway-dist --host 127.0.0.1 --port 5597 --strictPort',
    url:baseURL, reuseExistingServer:false,
    env:{STUDIO_TEST_PYTHON_AUTH:''},
  },
});
