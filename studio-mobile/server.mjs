// Production entry for the built H5. No Studio cookies or management endpoints are proxied.
import {createServer,request as httpRequest} from 'node:http';
import {request as httpsRequest} from 'node:https';
import {readFile,realpath} from 'node:fs/promises';
import {dirname,join,sep,extname} from 'node:path';
import {fileURLToPath} from 'node:url';
import {entryHeaders} from './src/entry-headers.ts';
import {allowedParentOrigins} from './src/protocol.ts';
const root=dirname(fileURLToPath(import.meta.url)),dist=await realpath(join(root,'dist'));
const target=new URL(process.env.STUDIO_MOBILE_API_TARGET??'http://127.0.0.1:18100');
const policy=entryHeaders(target.href,allowedParentOrigins(process.env.STUDIO_PARENT_ORIGINS??'http://127.0.0.1:5180'));
const types={'.html':'text/html; charset=utf-8','.js':'text/javascript; charset=utf-8','.css':'text/css; charset=utf-8','.svg':'image/svg+xml','.png':'image/png','.jpg':'image/jpeg','.woff2':'font/woff2'};
const server=createServer((req,res)=>void policy(req,res,()=>void handle(req,res)));
async function handle(req,res){
 try{
  const url=new URL(req.url,'http://h5.invalid');
  if(url.pathname.startsWith('/api/mobile/')){
   const headers={...req.headers};for(const name of ['cookie','host','connection','proxy-authorization','proxy-connection','upgrade'])delete headers[name];
   const upstream=(target.protocol==='https:'?httpsRequest:httpRequest)(new URL(url.pathname+url.search,target),{method:req.method,headers,timeout:125000},response=>{
    const outgoing={...response.headers};for(const name of ['set-cookie','connection','transfer-encoding'])delete outgoing[name];
    res.writeHead(response.statusCode??502,outgoing);response.pipe(res);
   });
   upstream.on('timeout',()=>upstream.destroy(new Error('timeout')));upstream.on('error',()=>{if(!res.headersSent){res.writeHead(502,{'Content-Type':'application/json'});res.end(JSON.stringify({code:'CHANNEL_UPSTREAM_UNAVAILABLE',message:'对话服务暂时不可用。'}));}else res.destroy();});
   res.on('close',()=>{if(!res.writableFinished)upstream.destroy();});req.pipe(upstream);return;
  }
  if(!['GET','HEAD'].includes(req.method)){res.writeHead(405);res.end();return;}
  const isEntry=url.pathname==='/'||/^\/(?:e|preview)\/[0-9a-f-]{36}\/?$/i.test(url.pathname);
  if(!isEntry&&!/^\/assets\/[A-Za-z0-9_.-]+$/.test(url.pathname)){res.writeHead(404);res.end();return;}
  const file=await realpath(join(dist,isEntry?'index.html':url.pathname.slice(1)));
  if(!file.startsWith(dist+sep)){res.writeHead(404);res.end();return;}
  const content=await readFile(file);res.setHeader('Content-Type',types[extname(file)]??'application/octet-stream');res.setHeader('Content-Length',content.length);
  res.setHeader('Cache-Control',isEntry?'no-store':'public, max-age=31536000, immutable');res.end(req.method==='HEAD'?undefined:content);
 }catch{if(!res.headersSent)res.writeHead(404);res.end();}
}
server.listen(Number(process.env.STUDIO_MOBILE_PORT??5181),process.env.STUDIO_MOBILE_HOST??'127.0.0.1',()=>console.log(`studio-mobile listening on ${server.address().port}`));
for(const signal of ['SIGTERM','SIGINT'])process.once(signal,()=>server.close());
