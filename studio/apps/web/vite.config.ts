import { defineConfig,type ProxyOptions } from 'vite';
import react from '@vitejs/plugin-react';
import tailwindcss from '@tailwindcss/vite';
import { fileURLToPath } from 'node:url';
import {consoleDiagnostics as log,safeErrorDetails} from '../../packages/domain/diagnostics.ts';

const configureProxy:NonNullable<ProxyOptions['configure']>=proxy=>{
  const started=new WeakMap<object,number>();
  proxy.on('proxyReq',(_outgoing,request)=>{started.set(request,performance.now());log.info({event:'proxy.request',method:request.method,path:request.url?.split('?')[0]},'Vite 开始转发');});
  proxy.on('proxyRes',(response,request)=>{log.info({event:'proxy.response',method:request.method,path:request.url?.split('?')[0],status:response.statusCode,requestId:response.headers['x-request-id'],durationMs:Math.round(performance.now()-(started.get(request)??performance.now()))},'Vite 收到后端响应头');});
  proxy.on('error',(error,request)=>log.error({event:'proxy.failed',method:request.method,path:request.url?.split('?')[0],error:safeErrorDetails(error)},'Vite 转发失败'));
};

export default defineConfig({
  root: fileURLToPath(new URL('.', import.meta.url)),
  envDir: fileURLToPath(new URL('../..', import.meta.url)),
  plugins: [react(), tailwindcss()],
  server: { host: '127.0.0.1', port: Number(process.env.WEB_PORT ?? 5173), strictPort: true, proxy: { '/agent/chat_stream': { target: `http://127.0.0.1:${process.env.APP_PORT ?? 3000}`,configure:configureProxy }, '/api': { target: `http://127.0.0.1:${process.env.APP_PORT ?? 3000}`,configure:configureProxy } } },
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
