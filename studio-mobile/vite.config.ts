import {defineConfig,loadEnv,type Plugin} from 'vite';
import {allowedParentOrigins} from './src/protocol.ts';
import {entryHeaders} from './src/entry-headers.ts';
import {fileURLToPath} from 'node:url';
const root=fileURLToPath(new URL('.',import.meta.url));
import react from '@vitejs/plugin-react';
export default defineConfig(({mode})=>{
 const env=loadEnv(mode,root,''),parents=allowedParentOrigins(env.VITE_STUDIO_PARENT_ORIGINS??'http://127.0.0.1:5180');
 const apiTarget=process.env.STUDIO_MOBILE_API_TARGET??'http://127.0.0.1:18100';
 const policy:Plugin={name:'experience-entry-policy',configureServer(server){server.middlewares.use(entryHeaders(apiTarget,parents));},configurePreviewServer(server){server.middlewares.use(entryHeaders(apiTarget,parents));}};
 const proxy={'/api/mobile':{target:apiTarget,changeOrigin:false}};
 return {root,plugins:[react(),policy],server:{host:'127.0.0.1',port:5181,strictPort:true,proxy},preview:{host:'127.0.0.1',port:5181,strictPort:true,proxy}};
});
