import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import tailwindcss from '@tailwindcss/vite';
import { fileURLToPath } from 'node:url';

export default defineConfig({
  root: fileURLToPath(new URL('.', import.meta.url)),
  envDir: fileURLToPath(new URL('../..', import.meta.url)),
  plugins: [react(), tailwindcss()],
  server: { host: '127.0.0.1', port: Number(process.env.WEB_PORT ?? 5173), strictPort: true, proxy: { '/api': { target: `http://127.0.0.1:${process.env.APP_PORT ?? 3000}` } } },
  build: {
    outDir: '../../dist/web',
    emptyOutDir: true,
    rollupOptions: {
      output: {
        manualChunks(id) {
          if (!id.includes('node_modules')) return undefined;
          if (/node_modules\/(?:\.pnpm\/[^/]+\/node_modules\/)?(?:react|react-dom|react-hook-form|@tanstack\/react-query)\//.test(id)) {
            return 'vendor-react';
          }
          if (/node_modules\/(?:\.pnpm\/[^/]+\/node_modules\/)?(?:@radix-ui|lucide-react)\//.test(id)) {
            return 'vendor-ui';
          }
          return 'vendor';
        },
      },
    },
  },
});
