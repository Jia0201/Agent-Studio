// Two real accounts in the same isolated MySQL workspace, using real captcha authentication.
import {request,expect} from '@playwright/test';
import {readFile,writeFile,mkdir,stat} from 'node:fs/promises';
import {createHash,randomBytes,randomUUID} from 'node:crypto';
import path from 'node:path';
const output=path.resolve('output/account-boundaries',new Date().toISOString().replaceAll(':','-')),state=path.resolve('../.local/v2-runtime');await mkdir(output,{recursive:true});
const hash=async p=>createHash('sha256').update(await readFile(p)).digest('hex');
const report={startedAt:new Date().toISOString(),scriptSha256:await hash('tests/account-boundary-live.mjs'),jarSha256:await hash('../studio-platform-java/target/studio-platform-java-0.1.0.jar'),checks:[]};
const base='http://127.0.0.1:5180',headers={Origin:base,'X-Studio-Request':'1'},owner=await request.newContext({storageState:path.join(state,'workbench-browser-state.json')}),other=await request.newContext();const password=randomBytes(24).toString('base64url'),phone='199'+String(Date.now()).slice(-8);
async function call(client,method,url,data){const r=await client.fetch(base+url,{method,data,headers:{...headers,'Idempotency-Key':randomUUID()}});return r;}
async function ok(client,method,url,data){const r=await call(client,method,url,data);expect(r.status(),await r.text()).toBeLessThan(300);return r.json();}
try{
 const first=await ok(owner,'GET','/api/auth/me');await ok(owner,'POST','/api/admin/members',{phone,password,role:'member'});
 const captcha=await ok(other,'GET','/api/auth/captcha');await writeFile(path.join(output,'captcha.png'),Buffer.from(captcha.image.split(',')[1],'base64'));const start=Date.now();console.log('CAPTCHA_READY '+path.join(output,'captcha.png'));
 let answer='';while(Date.now()-start<110000){try{const f=path.join(state,'boundary-captcha-answer.txt');if((await stat(f)).mtimeMs>start){answer=(await readFile(f,'utf8')).trim();break;}}catch{}await new Promise(r=>setTimeout(r,400));}if(!answer)throw Error('Captcha answer timeout');
 await ok(other,'POST','/api/auth/login/password',{phone,password,challengeId:captcha.challengeId,captcha:answer});const second=await ok(other,'GET','/api/auth/me');expect(second.workspaceId).toBe(first.workspaceId);expect(second.userId).not.toBe(first.userId);
 expect((await ok(other,'GET','/api/credentials')).length).toBe(0);expect((await ok(other,'GET','/api/deployments')).length).toBe(0);
 const models=await ok(owner,'GET','/api/deployments');expect(models.length).toBeGreaterThan(0);expect((await call(other,'GET','/api/deployments/'+models[0].id+'/parameter-settings?operation=chat')).status()).toBe(404);
 const agents=await ok(owner,'GET','/v2/agents');expect(agents.length).toBeGreaterThan(0);expect((await call(other,'GET','/v2/agents/'+agents[0].id)).status()).toBe(404);expect((await ok(other,'GET','/v2/agents')).length).toBe(0);
 expect((await call(other,'GET','/api/me/avatar')).status()).toBe(404);expect((await call(owner,'GET','/api/me/avatar')).status()).toBe(200);
 expect((await call(other,'GET','/api/tenants/'+first.tenantId+'/members')).status()).toBe(403);expect((await call(other,'POST','/api/admin/members',{phone:'19900009999',password,role:'admin'})).status()).toBe(403);
 const prompts=await ok(owner,'GET','/api/prompt-templates?limit=1');const id=prompts.items[0].id;expect((await call(other,'GET','/api/prompt-templates/'+id)).status()).toBe(200);expect((await call(other,'DELETE','/api/prompt-templates/'+id)).status()).toBe(403);
 report.checks.push('two real password/captcha sessions share workspace but private credentials, models, Agent definitions and avatars stay isolated','space-shared prompt readable but non-owner mutation denied','member cannot list tenant membership or create administrator');
 await ok(owner,'PUT','/api/tenants/'+first.tenantId+'/workspaces/'+first.workspaceId+'/members/'+second.userId,{role:'member',enabled:false});expect((await call(other,'GET','/api/auth/me')).status()).toBe(401);report.checks.push('administrator removes test member; next existing-cookie request returns 401');report.result='pass';
}catch(e){report.result='failed';report.error=e.message.replaceAll(password,'[redacted]');process.exitCode=1;}
finally{report.endedAt=new Date().toISOString();await writeFile(path.join(output,'report.json'),JSON.stringify(report,null,2));console.log(JSON.stringify({result:report.result,output,checks:report.checks,error:report.error}));await owner.dispose();await other.dispose();}
