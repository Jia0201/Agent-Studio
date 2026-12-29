import { createHash } from 'node:crypto';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import { defineConfig, loadEnv, normalizePath, type Plugin } from 'vite';
import react from '@vitejs/plugin-react';
import { a2uiLicenses } from '../studio-contracts/typescript/a2ui-licenses.ts';
import { entryHeaders } from './src/lib/entry-headers.ts';
import { allowedParentOrigins } from './src/lib/protocol.ts';

const rootDir = fileURLToPath(new URL('.', import.meta.url));
const srcDir = fileURLToPath(new URL('./src', import.meta.url));

const contractsDir = normalizePath(fileURLToPath(new URL('../studio-contracts/typescript', import.meta.url)));

// Watch the same local contracts as the workbench. A file: dependency can retain stale Vite exports.
const contractDependencies: Plugin = {
  name: 'studio-contract-dependencies',
  apply: 'serve',
  enforce: 'pre',
  resolveId(id, importer) {
    if (id === 'zod' && importer?.startsWith(contractsDir + '/')) {
      const entry = createRequire(import.meta.url).resolve('@agent-studio/contracts/legacy');
      return this.resolve(id, entry, { skipSelf: true });
    }
  },
};

export default defineConfig(({ mode, command }) => {
  const env = loadEnv(mode, rootDir, '');
  const parents = allowedParentOrigins(
    env.VITE_STUDIO_PARENT_ORIGINS ?? 'http://127.0.0.1:5180'
  );
  const apiTarget =
    process.env.STUDIO_MOBILE_API_TARGET ?? 'http://127.0.0.1:18100';

  const policy: Plugin = {
    name: 'experience-entry-policy',
    configureServer(server) {
      // React injects one inline Fast Refresh module. Only trust that exact module in development.
      const preamble = react.preambleCode.replace('__BASE__', server.config.base);
      const hash = createHash('sha256').update(preamble).digest('base64');
      const headers = entryHeaders(apiTarget, parents);
      server.middlewares.use((req, res, next) => headers(req, res, () => {
        const csp = res.getHeader('Content-Security-Policy');
        if (typeof csp === 'string') {
          res.setHeader('Content-Security-Policy',
            csp.replace("script-src 'self'", `script-src 'self' 'sha256-${hash}'`));
        }
        next();
      }));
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
    optimizeDeps: { exclude: ['@agent-studio/contracts'] },
    resolve: {
      alias: {
        '@': srcDir,
        ...(command === 'serve' ? { '@agent-studio/contracts': contractsDir } : {}),
      },
    },
    plugins: [contractDependencies, react(), policy, a2uiLicenses],
    server: {
      fs: { allow: [rootDir, contractsDir] },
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
                test: /[\\/]node_modules[\\/]zod[\\/]|[\\/]typescript[\\/](?:legacy|h5-control)/,
                priority: 20,
              },
              {
                name: 'vendor-card-contracts',
                test: /[\\/]typescript[\\/]a2ui(?:-visual)?\.(?:ts|css)/,
                priority: 15,
              },
            ],
          },
        },
      },
    },
  };
});
