import { defineConfig } from 'vitest/config';
import { resolve } from 'node:path';
export default defineConfig({test:{include:['tests/integration/**/*.test.ts'],fileParallelism:false,testTimeout:45000,hookTimeout:120000,reporters:['default',['json',{outputFile:resolve(process.env.STUDIO_TEST_OUTPUT??'output/integration/latest','results.json')}]]}});
