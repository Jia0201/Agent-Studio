import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import { defineConfig, normalizePath } from 'vite';
import { skillOcrAssets } from './config/skill-ocr.ts';
import react from '@vitejs/plugin-react';
import tailwindcss from '@tailwindcss/vite';
import { a2uiLicenses } from '../studio-contracts/typescript/a2ui-licenses.ts';
import {
  createDevProxy,
  createSameOriginGuardPlugin,
  resolveDevBridge,
} from './config/vite-dev-bridge.ts';

const rootDir = fileURLToPath(new URL('.', import.meta.url));
const srcDir = fileURLToPath(new URL('./src', import.meta.url));
const contractsDir = normalizePath(fileURLToPath(new URL('../studio-contracts/typescript', import.meta.url)));

// Local controlled-test bridge only. Credentials never enter the browser bundle.
// Production serving requires the platform's account/channel identity integration.
export default defineConfig(({ command, mode }) => {
  const bridge = resolveDevBridge(command, mode, rootDir);

  return {
    root: rootDir,
    envDir: false,
    envPrefix: [],
    define: { 'import.meta.env.VITE_STUDIO_H5_URL': JSON.stringify(bridge.h5Url) },
    optimizeDeps: {
      exclude: ['@agent-studio/contracts'],
    },
    resolve: {
      alias: {
        '@': srcDir,
        // pnpm file: copies get immutable module URLs. Watch the source during development.
        ...(command === 'serve' ? { '@agent-studio/contracts': contractsDir } : {}),
      },
    },
    plugins: [
      a2uiLicenses,
      {
        name: 'studio-contract-dependencies',
        apply: 'serve',
        enforce: 'pre',
        resolveId(id, importer) {
          // A web-only install provides Zod 4 through contracts. A2UI still needs its own Zod 3.
          if (id === 'zod' && importer?.startsWith(contractsDir + '/')) {
            const entry = createRequire(import.meta.url).resolve('@agent-studio/contracts/legacy');
            return this.resolve(id, entry, { skipSelf: true });
          }
        },
      },
      react(),
      skillOcrAssets(),
      tailwindcss(),
      createSameOriginGuardPlugin(bridge.compatibilityApi),
    ],
    server: {
      host: '127.0.0.1',
      port: 5180,
      strictPort: true,
      // Shared previews use the workbench notice. Vite still logs the diagnostic.
      hmr: { overlay: false },
      fs: {
        allow: [rootDir, contractsDir],
        // Vite replaces its default list when deny is supplied. Keep those protections.
        deny: [
          '.env', '.env.*', '*.{crt,pem,key,p12,pfx,cer,der}', '.npmrc', '.yarnrc.yml', '**/.git/**',
          '**/output/**', '**/.local/**',
        ],
      },
      watch: {
        ignored: ['**/output/**', '**/.playwright-cli/**', '**/dist/**'],
      },
      proxy: createDevProxy(bridge),
    },
    build: {
      outDir: 'dist',
      rolldownOptions: {
        input: {
          workbench: fileURLToPath(new URL('index.html', import.meta.url)),
          java: fileURLToPath(new URL('java.html', import.meta.url)),
        },
        output: {
          codeSplitting: {
            groups: [
              {
                name: 'vendor-react',
                test: /[\\/]node_modules[\\/](react|react-dom|react-router|scheduler)[\\/]/,
                priority: 40,
              },
              {
                name: 'vendor-query',
                test: /[\\/]node_modules[\\/](@tanstack[\\/]react-query|react-hook-form)[\\/]/,
                priority: 35,
              },
              {
                name: 'vendor-radix',
                test: /[\\/]node_modules[\\/]@radix-ui[\\/]/,
                priority: 30,
              },
              {
                name: 'vendor-icons',
                test: /[\\/]node_modules[\\/]lucide-react[\\/]/,
                priority: 25,
              },
              {
                name: 'vendor-markdown',
                test: /[\\/]node_modules[\\/](react-markdown|remark-|rehype-|unified|mdast-|hast-|micromark|unist-|vfile|property-information|comma-separated-tokens|space-separated-tokens|decode-named-character-reference|character-entities)/,
                priority: 20,
              },
              {
                name: 'vendor-codemirror-core',
                test: /[\\/]node_modules[\\/](@codemirror[\\/](view|state|commands|language)|style-mod|w3c-keyname|crelt)[\\/]/,
                priority: 24,
              },
              {
                name: 'vendor-codemirror-langs',
                test: /[\\/]node_modules[\\/](@codemirror[\\/]lang-|@lezer[\\/])/,
                priority: 20,
              },
              {
                name: 'vendor-contracts',
                test: /[\\/]node_modules[\\/](@agent-studio[\\/]contracts|zod)[\\/]|[\\/]studio-contracts[\\/]/,
                priority: 15,
              },
            ],
          },
        },
      },
    },
  };
});
