import { test as base,expect,type APIRequestContext,type BrowserContext } from '@playwright/test';
import { execFileSync } from 'node:child_process';
import { mkdtemp,readdir,readFile,writeFile,rm } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { loadEnvironment } from '../../scripts/cli';
const env=loadEnvironment(true);
type AuthState=Awaited<ReturnType<APIRequestContext['storageState']>>;

async function sanitizedTrace(context:BrowserContext,path:string,secrets:string[]){
  const temporary=await mkdtemp(join(tmpdir(),'studio-trace-'));
  try{const raw=join(temporary,'raw.zip'),extracted=join(temporary,'trace');await context.tracing.stop({path:raw});execFileSync('/usr/bin/ditto',['-x','-k',raw,extracted]);
    const scrub=async(directory:string)=>{for(const entry of await readdir(directory,{withFileTypes:true})){const file=join(directory,entry.name);if(entry.isDirectory()){await scrub(file);continue;}const bytes=await readFile(file);if(bytes.includes(0))continue;let text=bytes.toString('utf8');for(const secret of secrets.filter(Boolean))text=text.split(secret).join('[REDACTED]');text=text.replace(/studio_session=[a-f0-9]{64}/g,'studio_session=[REDACTED]');await writeFile(file,text);}};
    await scrub(extracted);execFileSync('/usr/bin/ditto',['-c','-k',extracted,path]);
  }finally{await rm(temporary,{recursive:true,force:true});}
}
export const test=base.extend<{studioContext:BrowserContext},{authState:AuthState}>({
  authState:[async({playwright},use)=>{
    // 独立 API context 在浏览器 Trace 启动前认证；测试报告不包含密码或图形码请求体。
    const client=await playwright.request.newContext({baseURL:env.WEB_ORIGIN,extraHTTPHeaders:{origin:env.WEB_ORIGIN,'x-studio-request':'1'}});
    try{const challenge=await(await client.get('/api/auth/captcha')).json();const login=await client.post('/api/auth/login/password',{data:{phone:env.ADMIN_PHONE,password:env.ADMIN_INITIAL_PASSWORD,challengeId:challenge.challengeId,captcha:'T3ST'}});expect(login.status()).toBe(200);await use(await client.storageState());}finally{await client.dispose();}
  },{scope:'worker'}],
  studioContext:async({browser,authState},use,testInfo)=>{
    const context=await browser.newContext({baseURL:env.WEB_ORIGIN,storageState:authState,viewport:{width:1440,height:1000},locale:'zh-CN',timezoneId:'Asia/Shanghai'});
    await context.tracing.start({screenshots:true,snapshots:true,sources:false});
    try{await use(context);}finally{
      if(testInfo.status!==testInfo.expectedStatus){const path=testInfo.outputPath('trace.zip');await sanitizedTrace(context,path,[...authState.cookies.map(c=>c.value),env.ADMIN_INITIAL_PASSWORD??'',env.MINIO_SECRET_KEY??'']);await testInfo.attach('脱敏浏览器 Trace',{path,contentType:'application/zip'});}
      else await context.tracing.stop();
      await context.close();
    }
  },
  page:async({studioContext},use)=>{const page=await studioContext.newPage();await use(page);},
});
export { expect,env };
