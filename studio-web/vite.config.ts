import {defineConfig} from 'vite';
import react from '@vitejs/plugin-react';
import tailwindcss from '@tailwindcss/vite';
import {readFileSync} from 'node:fs';
import {fileURLToPath} from 'node:url';

// Local controlled-test bridge only. Credentials never enter the browser bundle.
// Production serving requires the platform's account/channel identity integration.
export default defineConfig(({command})=>{
  const identity=command==='serve' && process.env.STUDIO_LOCAL_IDENTITY_FILE ? JSON.parse(readFileSync(process.env.STUDIO_LOCAL_IDENTITY_FILE,'utf8')) : null;
  const compatibilityApi=process.env.STUDIO_COMPAT_API_URL;
  if(compatibilityApi){const target=new URL(compatibilityApi);if(target.protocol!=='http:'||target.hostname!=='127.0.0.1'||target.username||target.password||target.pathname!=='/')throw new Error('Compatibility API must be an explicitly configured loopback HTTP origin');}
  return {root:fileURLToPath(new URL('.',import.meta.url)),envDir:false,plugins:[react(),tailwindcss(),{name:'local-same-origin-guard',configureServer(server){server.middlewares.use((req,res,next)=>{
    if(!compatibilityApi&&(req.url?.startsWith('/api/')||req.url?.startsWith('/agent/chat_stream/'))){res.statusCode=503;res.setHeader('Content-Type','application/json');res.end(JSON.stringify({code:'PLATFORM_API_UNAVAILABLE',message:'服务暂不可用，请稍后重试。'}));return;}
    if(req.url?.startsWith('/v2') && (req.headers['sec-fetch-site']==='cross-site' || (req.headers.origin && req.headers.origin!=='http://127.0.0.1:5180'))){res.statusCode=403;res.end('Cross-origin request denied');return;}next();
  });}}],server:{host:'127.0.0.1',port:5180,strictPort:true,watch:{ignored:['**/output/**','**/.playwright-cli/**','**/dist/**']},proxy:{...(compatibilityApi?{'/api':{target:compatibilityApi},'/agent/chat_stream':{target:compatibilityApi}}:{}),'/v2':{target:'http://127.0.0.1:18100',timeout:95000,proxyTimeout:90000,configure(proxy){if(identity)proxy.on('proxyReq',(req, incoming)=>{if(incoming.headers['x-studio-controlled-entry']==='1'&&!incoming.headers.cookie)req.setHeader('Authorization','Bearer '+identity.platformToken);});}}}},build:{outDir:'dist',rollupOptions:{input:{workbench:fileURLToPath(new URL('index.html',import.meta.url)),java:fileURLToPath(new URL('java.html',import.meta.url))}}}};
});
