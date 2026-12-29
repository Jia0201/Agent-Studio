import {createServer,request as httpRequest,type Server} from 'node:http';
import {afterEach,describe,it,expect,vi} from 'vitest';
import {entryHeaders} from '../entry-headers';
const id='a1234567-1234-1234-1234-123456789abc';
const servers:Server[]=[];
async function server(transport:typeof fetch){const middleware=entryHeaders('http://internal.test:18100',new Set(['https://studio.example']),transport),s=createServer((req,res)=>void middleware(req,res,()=>{res.setHeader('Content-Type','text/html');res.end('<html>real response</html>');}));servers.push(s);await new Promise<void>(r=>s.listen(0,'127.0.0.1',r));return `http://127.0.0.1:${(s.address() as {port:number}).port}`;}
afterEach(async()=>{await Promise.all(servers.splice(0).map(s=>new Promise<void>((resolve,reject)=>s.close(e=>e?reject(e):resolve()))));});
describe('per-experience HTTP frame policy',()=>{
 it('uses server publication origins, never the browser parentOrigin or shared Studio allowlist',async()=>{
  const transport=vi.fn().mockResolvedValue(new Response(JSON.stringify({experienceId:id,accessMode:'public',embedOrigins:['https://customer.example']}))),base=await server(transport);
  const res=await fetch(`${base}/e/${id}?parentOrigin=https://attacker.test`);
  expect(res.status).toBe(200);
  const csp=res.headers.get('content-security-policy')??'';
  expect(csp).toContain("default-src 'self'");
  expect(csp).toContain("object-src 'none'");
  expect(csp).toContain('frame-ancestors https://customer.example');
  expect(res.headers.get('cache-control')).toBe('no-store');
  expect(String(transport.mock.calls[0][0])).toBe(`http://internal.test:18100/api/mobile/experiences/${id}/entry`);
 });
 it('fails closed for service failure, malformed policy, and unpublished entries',async()=>{
  for(const response of [new Response(JSON.stringify({experienceId:id,accessMode:'customer',embedOrigins:[]})),new Response('{}',{status:503}),new Response('{}',{status:404}),new Response(JSON.stringify({experienceId:id,accessMode:'public',embedOrigins:['*']})),new Response(JSON.stringify({experienceId:'other',accessMode:'public',embedOrigins:[]}))]){
   const base=await server(vi.fn().mockResolvedValue(response)),res=await fetch(`${base}/e/${id}`);
   expect(res.status).toBeGreaterThanOrEqual(400);
   expect(res.headers.get('content-security-policy')).toContain("frame-ancestors 'none'");
   expect(res.headers.get('content-type')).toBe('text/plain; charset=utf-8');
   expect(await res.text()).toBe(response.status===404?'体验链接无效或已下线，请确认链接。':'服务暂时不可用，请稍后再试～');
  }
 });
 it('permits top-level only without embeds and keeps preview on its own allowlist',async()=>{
  const transport=vi.fn().mockResolvedValue(new Response(JSON.stringify({experienceId:id,accessMode:'public',embedOrigins:[]}))),base=await server(transport);
  expect((await fetch(`${base}/e/${id}`)).headers.get('content-security-policy')).toContain("frame-ancestors 'none'");
  expect((await fetch(`${base}/preview/${id}`)).headers.get('content-security-policy')).toContain('frame-ancestors https://studio.example');
  expect(transport).toHaveBeenCalledTimes(1);
 });
 it('blocks uppercase /E/ gate bypass and encoded traversal paths',async()=>{
  const transport=vi.fn().mockResolvedValue(new Response(JSON.stringify({experienceId:id,accessMode:'public',embedOrigins:['https://customer.example']}))),base=await server(transport);
  const upper=await fetch(`${base}/E/${id}`);
  expect(upper.status).toBe(404);
  expect(upper.headers.get('content-security-policy')).toContain("frame-ancestors 'none'");
  const target=new URL(base);
  for(const rawPath of [`/api/%2e%2e/e/${id}`,`/api/../e/${id}`]){
   const raw=await new Promise<{status:number;csp:string|undefined}>((resolve,reject)=>{
    const req=httpRequest({hostname:target.hostname,port:target.port,path:rawPath,method:'GET'},res=>{
     res.resume();
     const policy=res.headers['content-security-policy'];
     resolve({status:res.statusCode??0,csp:Array.isArray(policy)?policy.join(', '):policy});
    });
    req.on('error',reject);req.end();
   });
   expect(raw.status).toBe(400);
   expect(raw.csp).toContain("frame-ancestors 'none'");
  }
  expect(transport).not.toHaveBeenCalled();
 });
});
