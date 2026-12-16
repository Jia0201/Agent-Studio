import { fileURLToPath } from 'node:url';
import { defineConfig } from 'vite';
import { skillOcrAssets } from './config/skill-ocr.ts';
import react from '@vitejs/plugin-react';
import tailwindcss from '@tailwindcss/vite';
import {
  createDevProxy,
  createSameOriginGuardPlugin,
  resolveDevBridge,
} from './config/vite-dev-bridge.ts';

const rootDir = fileURLToPath(new URL('.', import.meta.url));
const srcDir = fileURLToPath(new URL('./src', import.meta.url));

// Local controlled-test bridge only. Credentials never enter the browser bundle.
// Production serving requires the platform's account/channel identity integration.
export default defineConfig(({ command }) => {
  const bridge = resolveDevBridge(command);

  return {
    root: rootDir,
    envDir: false,
    // The local TypeScript package changes without a lockfile/version bump.
    // Serving it as ESM avoids stale named exports in Vite's dependency cache.
    optimizeDeps: {
      exclude: ['@agent-studio/contracts'],
    },
    resolve: {
      alias: {
        '@': srcDir,
      },
    },
    plugins: [
      react(),
      skillOcrAssets(),
      tailwindcss(),
      createSameOriginGuardPlugin(bridge.compatibilityApi),
    ],
    server: {
      host: '127.0.0.1',
      port: 5180,
      strictPort: true,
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
