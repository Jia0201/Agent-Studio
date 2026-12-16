import { fileURLToPath } from 'node:url';
import { defineConfig } from 'vitest/config';

const srcDir = fileURLToPath(new URL('./src', import.meta.url));

export default defineConfig({
  resolve: {
    alias: {
      '@': srcDir,
    },
  },
  test: {
    include: ['src/**/*.test.tsx'],
    fileParallelism: false,
    reporters: [
      'default',
      ['json', { outputFile: 'output/workbench-tests.json' }],
    ],
  },
});
