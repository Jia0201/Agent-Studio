import { fileURLToPath } from 'node:url';
import { defineConfig, loadEnv, type Plugin } from 'vite';
import react from '@vitejs/plugin-react';
import { entryHeaders } from './src/lib/entry-headers.ts';
import { allowedParentOrigins } from './src/lib/protocol.ts';

const rootDir = fileURLToPath(new URL('.', import.meta.url));
const srcDir = fileURLToPath(new URL('./src', import.meta.url));

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, rootDir, '');
  const parents = allowedParentOrigins(
    env.VITE_STUDIO_PARENT_ORIGINS ?? 'http://127.0.0.1:5180'
  );
  const apiTarget =
    process.env.STUDIO_MOBILE_API_TARGET ?? 'http://127.0.0.1:18100';

  const policy: Plugin = {
    name: 'experience-entry-policy',
    configureServer(server) {
      server.middlewares.use(entryHeaders(apiTarget, parents));
    },
    configurePreviewServer(server) {
      server.middlewares.use(entryHeaders(apiTarget, parents));
    },
  };

  const proxy = {
    '/api/mobile': {
      target: apiTarget,
      changeOrigin: false,
    },
  };

  return {
    root: rootDir,
    resolve: {
      alias: {
        '@': srcDir,
      },
    },
    plugins: [react(), policy],
    server: {
      host: '127.0.0.1',
      port: 5181,
      strictPort: true,
      proxy,
    },
    preview: {
      host: '127.0.0.1',
      port: 5181,
      strictPort: true,
      proxy,
    },
    build: {
      outDir: 'dist',
      rolldownOptions: {
        output: {
          codeSplitting: {
            groups: [
              {
                name: 'vendor-react',
                test: /[\\/]node_modules[\\/](react|react-dom|scheduler)[\\/]/,
                priority: 40,
              },
              {
                name: 'vendor-markdown',
                test: /[\\/]node_modules[\\/](react-markdown|remark-|rehype-|unified|mdast-|hast-|micromark|unist-|vfile|property-information|decode-named-character-reference|character-entities)/,
                priority: 30,
              },
              {
                name: 'vendor-contracts',
                test: /[\\/]node_modules[\\/](@agent-studio[\\/]contracts|zod)[\\/]|[\\/]studio-contracts[\\/]/,
                priority: 20,
              },
            ],
          },
        },
      },
    },
  };
});
