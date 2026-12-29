import {createServer,request as httpRequest} from 'node:http';
import {spawn} from 'node:child_process';
import {once} from 'node:events';
import {fileURLToPath} from 'node:url';
import {expect,it} from 'vitest';
it('built H5 serves publication CSP and proxies only consumer APIs without Studio cookies',async()=>{
 const id='a1234567-1234-1234-1234-123456789abc';let observed:Record<string,unknown>={};
 const upstream=createServer((req,res)=>{
  if (req.headers.accept === 'image/png') {
   observed={cookie:req.headers.cookie,authorization:req.headers.authorization,path:req.url};
   res.writeHead(200, {'Content-Type':'image/png','Cache-Control':'private, no-store'});
   res.end(Uint8Array.of(137,80,78,71));
   return;
  }
  if (req.headers.accept === 'text/event-stream') {
   res.writeHead(200, {'Content-Type':'text/event-stream; charset=utf-8'});
   res.end(': connected\n\n');
   return;
  }
  res.setHeader('Content-Type','application/json');
  if(req.url===`/api/mobile/experiences/${id}/entry`)res.end(JSON.stringify({experienceId:id,accessMode:'public',embedOrigins:['https://customer.example']}));
  else {observed={cookie:req.headers.cookie,authorization:req.headers.authorization,origin:req.headers.origin,path:req.url};res.setHeader('Set-Cookie','should-not-reach-consumer=1');res.end('{"items":[]}');}
 });
 await new Promise<void>(r=>upstream.listen(0,'127.0.0.1',r));
 const child=spawn(process.execPath,['--experimental-strip-types','server.mjs'],{cwd:fileURLToPath(new URL('../../..',import.meta.url)),env:{...process.env,STUDIO_MOBILE_PORT:'0',STUDIO_MOBILE_API_TARGET:`http://127.0.0.1:${(upstream.address() as {port:number}).port}`,STUDIO_PARENT_ORIGINS:'https://studio.example'},stdio:['ignore','pipe','pipe']});
 let errors='';child.stderr.on('data',v=>errors+=String(v));
 try {
  const port=await new Promise<string>((resolve,reject)=>{const timer=setTimeout(()=>reject(new Error('H5 start timeout: '+errors)),10000);child.once('exit',()=>{clearTimeout(timer);reject(new Error('H5 process exited: '+errors));});child.stdout.on('data',b=>{const match=/listening on (\d+)/.exec(String(b));if(match){clearTimeout(timer);resolve(match[1]);}});});
  const base=`http://127.0.0.1:${port}`,page=await fetch(`${base}/e/${id}?parentOrigin=https://attacker.test`);
  expect(page.status).toBe(200);
  expect(page.headers.get('content-security-policy')).toContain('frame-ancestors https://customer.example');
  expect(page.headers.get('content-security-policy')).toContain("default-src 'self'");
  expect(page.headers.get('content-security-policy')).toContain("script-src 'self';");
  expect(await page.text()).toContain('<div id="root">');
  expect((await fetch(`${base}/E/${id}`)).status).toBe(404);
  const rawTraversalStatus=await new Promise<number>((resolve,reject)=>{
   const req=httpRequest({hostname:'127.0.0.1',port:Number(port),path:'/api/mobile/%2e%2e/auth/me',method:'GET'},res=>{res.resume();resolve(res.statusCode??0);});
   req.on('error',reject);req.end();
  });
  expect(rawTraversalStatus).toBe(400);
  const result=await fetch(base+'/api/mobile/experience-channel/sessions',{headers:{Cookie:'studio_session=must-not-forward',Authorization:'Bearer controlled-consumer',Origin:'http://h5.example'}});
  const events=await fetch(base+'/api/mobile/experience-channel/sessions/'+id+'/events?runId='+id+'&after=0',{headers:{Accept:'text/event-stream'}});
  expect(events.headers.get('x-accel-buffering')).toBe('no');
  expect(events.headers.get('cache-control')).toContain('no-store');
  expect(await events.text()).toBe(': connected\n\n');
  expect(result.status).toBe(200);expect(result.headers.get('set-cookie')).toBeNull();expect(observed).toEqual({cookie:undefined,authorization:'Bearer controlled-consumer',origin:'http://h5.example',path:'/api/mobile/experience-channel/sessions'});
  for (const path of ['/api/mobile/experience-channel/icon', '/api/mobile/channel/sessions/'+id+'/icon']) {
    const icon = await fetch(base+path, {headers:{Accept:'image/png', Cookie:'studio_session=must-not-forward',Authorization:'Bearer controlled-consumer'}});
    expect(icon.headers.get('content-type')).toBe('image/png');
    expect(icon.headers.get('cache-control')).toContain('no-store');
    expect(new Uint8Array(await icon.arrayBuffer())).toEqual(Uint8Array.of(137,80,78,71));
    expect(observed).toEqual({cookie:undefined,authorization:'Bearer controlled-consumer',path});
  }
  for (const name of ['a2ui', 'client']) {
    const notice = await fetch(base + '/assets/' + name + '-licenses.txt');
    expect(notice.status).toBe(200);
    expect(notice.headers.get('content-type')).toContain('text/plain');
    expect(notice.headers.get('cache-control')).toBe('no-store');
    expect(await notice.text()).toContain(name === 'a2ui' ? '@a2ui/react@' : 'react-markdown@');
  }
  expect((await fetch(base+'/api/auth/me')).status).toBe(404);expect((await fetch(base+'/server.mjs')).status).toBe(404);
 } finally {if(child.exitCode===null){child.kill('SIGTERM');await once(child,'exit');}await new Promise<void>(r=>upstream.close(()=>r()));}
},15000);
