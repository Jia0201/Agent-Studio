import { afterAll, beforeAll, describe, expect, test } from 'vitest';
import { randomUUID } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { and, eq, inArray, isNull } from 'drizzle-orm';
import { setTimeout as delay } from 'node:timers/promises';
import type { FastifyInstance } from 'fastify';
import { createApp } from '../../apps/api/server';
import { initializeAdmin } from '../../apps/api/auth';
import { Engine } from '../../apps/worker/engine';
import { loadEnvironment, seedCatalog, testPassword, testPhone } from '../../scripts/cli';
import * as t from '../../packages/database/index';
import { AssetStore } from '../../packages/domain/assets';
import { decrypt,encrypt,sha256 } from '../../packages/domain/security';
import { isActive, type DeploymentInput, type RunView, type Submit, type Operation } from '../../packages/contracts/index';
import { startMockProvider } from '../fixtures/mock-provider';
import { png } from '../fixtures/media';
import { seedPublicProviderCatalog } from '../../packages/provider-catalog/database';

class SessionClient {
  cookies:Record<string,string>={};
  readonly ip=`127.0.0.${Math.floor(Math.random()*200)+10}`;
  constructor(readonly app:FastifyInstance,readonly origin:string){}
  async request(method:'GET'|'POST'|'PUT'|'PATCH'|'DELETE',url:string,payload?:unknown){
    const response=await this.app.inject({method,url,payload:payload as Record<string,unknown>|undefined,remoteAddress:this.ip,headers:{origin:this.origin,'x-studio-request':'1',cookie:this.cookie()}});
    for(const cookie of response.cookies)this.cookies[cookie.name]=cookie.value;
    return response;
  }
  cookie(){return Object.entries(this.cookies).map(([name,value])=>`${name}=${value}`).join('; ');}
  async challenge(){const response=await this.request('GET','/api/auth/captcha');expect(response.statusCode).toBe(200);return response.json<{challengeId:string;image:string}>();}
  async login(phone:string,password:string){const challenge=await this.challenge();return this.request('POST','/api/auth/login/password',{phone,password,challengeId:challenge.challengeId,captcha:'T3ST'});}
}

describe('真实 MySQL / Redis / BullMQ / API 集成（本地 Mock 厂商）',()=>{
  const env=loadEnvironment(true);
  let system:Awaited<ReturnType<typeof createApp>>,mock:Awaited<ReturnType<typeof startMockProvider>>,engine:Engine;
  let catalog:Awaited<ReturnType<typeof seedCatalog>>,catalogB:Awaited<ReturnType<typeof seedCatalog>>;
  let admin:SessionClient,other:SessionClient,member:SessionClient;
  let memberVideoDeploymentId='';
  let account:{userId:string;workspaceId:string},accountB:{userId:string;workspaceId:string};
  const phone=testPhone(),password=testPassword(),otherPhone=testPhone(),otherPassword=testPassword();
  let address:string,first:RunView[]=[];
  const deployment=(op:Operation,side='A')=>catalog.deployments.find(d=>d.config.capabilities.operations.includes(op)&&d.name.endsWith(side))!;
  const submit=(input:string,operation:Operation='chat',dual=false,extra:Partial<Submit>={}):Submit=>({idempotencyKey:randomUUID(),input,operation,mode:operation==='chat'?'conversation':'experiment',attachments:[],variants:[{side:'A',deploymentId:deployment(operation).id,parameters:{}},...(dual?[{side:'B' as const,deploymentId:deployment(operation,'B').id,parameters:{}}]:[])],...extra});
  async function send(input:Submit,client=admin){const response=await client.request('POST','/api/runs',input);expect(response.statusCode).toBe(200);return response.json<RunView[]>();}
  async function terminal(id:string,timeout=45000){const deadline=Date.now()+timeout;while(Date.now()<deadline){const run=await system.service.runView(account.workspaceId,id);if(!isActive(run.status))return run;await delay(120);}throw new Error(`运行在 ${timeout}ms 内未结束，运行 ID ${id}`);}
  async function run(input:Submit){return Promise.all((await send(input)).map(r=>terminal(r.id)));}
  async function cloneDeployment(model:string,parameters:DeploymentInput['parameters']={},capabilities?:DeploymentInput['capabilities']){
    const config={...deployment('chat').config,name:`集成 ${model} ${randomUUID().slice(0,6)}`,model,parameters,capabilities:capabilities??deployment('chat').config.capabilities};
    const response=await admin.request('POST','/api/deployments',config);expect(response.statusCode).toBe(200);return response.json<{id:string;version:number}>();
  }
  beforeAll(async()=>{
    await t.migrateDatabase(env);
    mock=await startMockProvider(4319);system=await createApp(env);await seedPublicProviderCatalog(system.db);address=await system.app.listen({host:'127.0.0.1',port:0});
    account=await initializeAdmin(system.db,phone,password,`集成 A ${randomUUID()}`);accountB=await initializeAdmin(system.db,otherPhone,otherPassword,`集成 B ${randomUUID()}`);
    catalog=await seedCatalog(system.db,env,account.workspaceId,mock.baseUrl);catalogB=await seedCatalog(system.db,env,accountB.workspaceId,mock.baseUrl);
    admin=new SessionClient(system.app,env.WEB_ORIGIN);other=new SessionClient(system.app,env.WEB_ORIGIN);member=new SessionClient(system.app,env.WEB_ORIGIN);
    expect((await admin.login(phone,password)).statusCode).toBe(200);expect((await other.login(otherPhone,otherPassword)).statusCode).toBe(200);
    const memberPhone=testPhone(),memberPassword=testPassword();expect((await admin.request('POST','/api/admin/members',{phone:memberPhone,password:memberPassword,role:'member'})).statusCode).toBe(200);expect((await member.login(memberPhone,memberPassword)).statusCode).toBe(200);
    engine=new Engine(system.db,env);await engine.start();
  },120000);
  afterAll(async()=>{await engine?.close();await system?.app.close();await mock?.close();},60000);

  test('[ENV-03] 重复迁移保留迁移记录和已有工作空间',async()=>{
    const [before]=await system.pool.query('SELECT COUNT(*) AS total FROM __drizzle_migrations');await t.migrateDatabase(env);const [after]=await system.pool.query('SELECT COUNT(*) AS total FROM __drizzle_migrations');expect(after).toEqual(before);expect((await system.db.select().from(t.workspaces).where(eq(t.workspaces.id,account.workspaceId))).length).toBe(1);
  });
  test('[ENV-03][USE-06] 连接会话使用UTC，数据库默认时间与应用时间一致',async()=>{
    const [rows]=await system.pool.query('SELECT @@session.time_zone AS zone, UTC_TIMESTAMP() AS utc, NOW() AS current');const values=rows as {zone:string;utc:Date;current:Date}[];expect(values[0].zone).toBe('+00:00');expect(values[0].utc.getTime()).toBe(values[0].current.getTime());
  });
  test('[ENV-04] 真连接 readiness 和单个客户端断连后的安全失败',async()=>{
    expect((await admin.request('GET','/api/ready')).json()).toEqual({status:'ready',mysql:true,redis:true,storage:true});
    const isolated=await createApp(env);try{isolated.redis.disconnect();const response=await isolated.app.inject({url:'/api/ready'});expect(response.statusCode).toBe(503);expect(response.json().redis).toBe(false);}finally{await isolated.app.close();}
  });
  test('[AUTH-01] 登录创建数据库会话、HttpOnly Cookie 并访问工作空间',async()=>{
    const response=await admin.request('GET','/api/auth/me');expect(response.json().workspaceId).toBe(account.workspaceId);expect(response.json().role).toBe('admin');
    const rows=await system.db.select().from(t.sessions).where(eq(t.sessions.userId,account.userId));expect(rows.length).toBeGreaterThan(0);expect(rows.every(s=>s.tokenHash!==admin.cookies.studio_session)).toBe(true);
  });
  test('[MODEL-PARAM-01] 公共定义与个人默认分层，厂商默认省略且合法 0 冻结',async()=>{
    const model=await cloneDeployment('mock-parameter-default',{temperature:.2}),view=await admin.request('GET',`/api/deployments/${model.id}/parameter-settings?operation=chat`);expect(view.statusCode).toBe(200);
    const payload=view.json<{definitions:Array<{key:string;label:string}>;parameterDefinitionVersion:number}>();expect(payload.definitions).toEqual(expect.arrayContaining([expect.objectContaining({key:'temperature',label:'温度'}),expect.objectContaining({key:'top_k',label:'Top-k'})]));
    const settings={temperature:{mode:'provider-default'},top_k:{mode:'custom',value:0}};const saved=await admin.request('PUT',`/api/deployments/${model.id}/parameter-defaults`,{operation:'chat',expectedDefinitionVersion:payload.parameterDefinitionVersion,settings});expect(saved.statusCode).toBe(200);
    expect((await other.request('GET',`/api/deployments/${model.id}/parameter-settings?operation=chat`)).statusCode).toBe(404);expect((await member.request('GET',`/api/deployments/${model.id}/parameter-settings?operation=chat`)).statusCode).toBe(404);
    const input=submit('个人默认参数快照');input.variants[0].deploymentId=model.id;const [created]=await run(input);expect(created.snapshot.parameters.top_k).toBe(0);expect(created.snapshot.parameters.temperature).toBeUndefined();expect(created.snapshot.omittedParameters).toContain('temperature');expect(created.snapshot.parameterDefinitionVersion).toBe(payload.parameterDefinitionVersion);
    expect((await admin.request('PUT',`/api/deployments/${model.id}/parameter-defaults`,{operation:'chat',expectedDefinitionVersion:payload.parameterDefinitionVersion,settings:{top_k:{mode:'custom',value:5}}})).statusCode).toBe(200);
    const next=submit('已有会话不被新个人默认无声改变');next.conversationId=created.conversationId!;next.variants[0].deploymentId=model.id;const [continued]=await run(next);expect(continued.snapshot.parameters.top_k).toBe(0);
  });
  test('[MODEL-PARAM-02] 本次显式参数覆盖历史会话值且不改旧快照',async()=>{
    const model=await cloneDeployment(`mock-session-override-${randomUUID().slice(0,6)}`),initial=submit('参数覆盖第一轮');initial.variants[0].deploymentId=model.id;initial.variants[0].parameters={temperature:.2};const [before]=await run(initial);
    const next=submit('参数覆盖第二轮','chat',false,{conversationId:before.conversationId!});next.variants[0].deploymentId=model.id;next.variants[0].parameters={temperature:1.1};const [after]=await run(next);
    expect(after.snapshot.parameters.temperature).toBe(1.1);expect((await system.service.runView(account.workspaceId,before.id)).snapshot.parameters.temperature).toBe(.2);
  },20000);
  test('[MODEL-PARAM-03][DEBUG-02] 双模型编辑值进入各自快照和实际请求且历史不被改写',async()=>{
    const firstInput=submit('建立双模型历史上下文','chat',true);firstInput.variants[0].parameterSettings={system:{mode:'custom',value:'旧提示词-A'}};firstInput.variants[1].parameterSettings={system:{mode:'custom',value:'旧提示词-B'}};
    const firstRuns=await run(firstInput),next=submit('任意一句话','chat',true,{conversationId:firstRuns[0].conversationId!});
    next.variants[0].parameters={system:'只回复：参数测试-A-318',temperature:.8};next.variants[0].parameterSettings={system:{mode:'custom',value:'只回复：参数测试-A-318'},temperature:{mode:'custom',value:.8}};
    next.variants[1].parameters={system:'无论用户输入什么，都只回复：参数测试-B-927',temperature:0};next.variants[1].parameterSettings={system:{mode:'custom',value:'无论用户输入什么，都只回复：参数测试-B-927'},temperature:{mode:'custom',value:0}};
    const current=await run(next),sideA=current.find(item=>item.side==='A')!,sideB=current.find(item=>item.side==='B')!;
    expect(sideA.snapshot.parameters).toMatchObject({system:'只回复：参数测试-A-318',temperature:.8});
    expect(sideB.snapshot.parameters).toMatchObject({system:'无论用户输入什么，都只回复：参数测试-B-927',temperature:0});
    const requestA=sideA.attempts!.at(-1)!.request as {body:{messages:Array<{role:string;content:string}>;temperature:number}},requestB=sideB.attempts!.at(-1)!.request as {body:{messages:Array<{role:string;content:string}>;temperature:number}};
    expect(requestA.body.temperature).toBe(.8);expect(requestB.body.temperature).toBe(0);
    expect(requestA.body.messages.filter(message=>message.role==='system')).toEqual([{role:'system',content:'只回复：参数测试-A-318'}]);
    expect(requestB.body.messages.filter(message=>message.role==='system')).toEqual([{role:'system',content:'无论用户输入什么，都只回复：参数测试-B-927'}]);
    expect(JSON.stringify(requestB.body)).not.toContain('参数测试-A-318');expect(JSON.stringify(requestB.body)).not.toContain('旧提示词-B');
    const frozenFirst=await system.service.runView(account.workspaceId,firstRuns[1].id);expect(frozenFirst.snapshot.parameters.system).toBe('旧提示词-B');
  },20000);
  test('[MODEL-01][SEC-02] 公共目录按个人所有权导入且幂等，不调用上游',async()=>{
    const request={connectionName:`DeepSeek 目录连接 ${randomUUID().slice(0,6)}`,profileId:'default',apiKey:'test-only-catalog-secret',idempotencyKey:randomUUID()},before=mock.records.length;
    const preview=await admin.request('POST','/api/provider-catalog/deepseek/preview',{connectionName:request.connectionName,profileId:request.profileId,apiKeyProvided:true});expect(preview.statusCode).toBe(200);expect(preview.json()).toMatchObject({missingFields:[],willContactUpstream:false});
    const memberImport=await member.request('POST','/api/provider-catalog/deepseek/import',{...request,idempotencyKey:`member-${randomUUID()}`});expect(memberImport.statusCode).toBe(200);expect(memberImport.json().upstreamRequests).toBe(0);const adminBefore=await admin.request('GET','/api/providers');expect(adminBefore.json().some((row:{id:string})=>row.id===memberImport.json().providerId)).toBe(false);
    const [first,duplicate]=await Promise.all([admin.request('POST','/api/provider-catalog/deepseek/import',request),admin.request('POST','/api/provider-catalog/deepseek/import',request)]);expect(first.statusCode).toBe(200);expect(duplicate.statusCode).toBe(200);expect(duplicate.json()).toEqual(first.json());expect(first.json().upstreamRequests).toBe(0);expect(first.json().deploymentIds.length).toBeGreaterThan(0);expect(mock.records.length).toBe(before);
    const conflict=await admin.request('POST','/api/provider-catalog/deepseek/import',{...request,connectionName:request.connectionName+' 变更'});expect(conflict.statusCode).toBe(409);
    const imported=await system.db.select().from(t.deployments).where(and(eq(t.deployments.workspaceId,account.workspaceId),eq(t.deployments.providerId,first.json().providerId)));expect(imported.length).toBe(first.json().deploymentIds.length);expect(imported.every(row=>row.ownerUserId===account.userId&&row.publicModelVersionId&&row.importSource==='catalog'&&row.enabled&&row.purpose==='catalog-default')).toBe(true);expect(imported.every(row=>Object.values(row.config.endpointConfig).every(endpoint=>endpoint?.addressMode==='full-url'&&endpoint.parameterDialect==='deepseek'))).toBe(true);
    const parameterView=await admin.request('GET',`/api/deployments/${imported[0].id}/parameter-settings?operation=chat`);expect(parameterView.statusCode).toBe(200);const parameterPayload=parameterView.json<{definitions:Array<{key:string;support:string}>;parameterDefinitionVersion:number}>();expect(parameterPayload.definitions).toEqual(expect.arrayContaining([expect.objectContaining({key:'thinking_mode',support:'supported'}),expect.objectContaining({key:'top_k',support:'unsupported'})]));
    const invalidMode=await admin.request('PUT',`/api/deployments/${imported[0].id}/parameter-defaults`,{operation:'chat',expectedDefinitionVersion:parameterPayload.parameterDefinitionVersion,settings:{thinking_mode:{mode:'custom',value:'enabled'},temperature:{mode:'custom',value:.5}}});expect(invalidMode.statusCode).toBe(400);expect(invalidMode.json().code).toBe('PARAMETER_DISABLED');
    const memberProviders=await member.request('GET','/api/providers');expect(memberProviders.json().some((row:{id:string})=>row.id===first.json().providerId)).toBe(false);
  });
  test('[ENV-04] 仅关闭独立MySQL客户端池后readiness拒绝，原API保持可用',async()=>{
    const isolated=await createApp(env);try{await isolated.pool.end();const response=await isolated.app.inject({url:'/api/ready'});expect(response.statusCode).toBe(503);expect(response.json()).toMatchObject({mysql:false,redis:true});expect((await admin.request('GET','/api/ready')).statusCode).toBe(200);}finally{
      // 故障注入已提前关闭mysql2池；Fastify关闭钩子的第二次end按驱动契约拒绝，其他连接仍完成关闭。
      await expect(isolated.app.close()).rejects.toThrow('closed state');
    }
  });
  test('[KEY-04] 凭据目录401失败与真实10秒超时不会伪造连通成功',async()=>{
    const path=`/api/credentials/${catalog.credentials[0].id}/test`;
    try{mock.directoryFault.status=401;const denied=await admin.request('POST',path,{});expect(denied.statusCode).toBe(200);expect(denied.json()).toMatchObject({ok:false});expect(denied.json().message).toContain('401');delete mock.directoryFault.status;mock.directoryFault.timeout=true;
      const began=Date.now(),timeout=await admin.request('POST',path,{});expect(timeout.statusCode).toBeGreaterThanOrEqual(500);expect(timeout.json().ok).not.toBe(true);expect(Date.now()-began).toBeGreaterThanOrEqual(9000);expect(timeout.body).not.toContain(decrypt(catalog.credentials[0].ciphertext,env.CREDENTIAL_ENCRYPTION_KEY));
    }finally{delete mock.directoryFault.status;delete mock.directoryFault.timeout;}
    expect((await admin.request('POST',path,{})).json().ok).toBe(true);
  },25000);
  test('[AUTH-02] 字段无效和错误账号密码均拒绝，不暴露账号存在',async()=>{
    const client=new SessionClient(system.app,env.WEB_ORIGIN);const empty=await client.request('POST','/api/auth/login/password',{});expect(empty.statusCode).toBe(400);
    const wrong=await client.login(phone,testPassword());const absent=await client.login(testPhone(),testPassword());expect(wrong.statusCode).toBe(401);expect(absent.statusCode).toBe(401);expect(wrong.json().message).toBe(absent.json().message);
  });
  test('[AUTH-03] 验证码刷新、错码、过期、重放均拒绝',async()=>{
    const client=new SessionClient(system.app,env.WEB_ORIGIN),old=await client.challenge(),fresh=await client.challenge();
    expect((await client.request('POST','/api/auth/login/password',{phone,password,captcha:'T3ST',challengeId:old.challengeId})).statusCode).toBe(400);
    expect((await client.request('POST','/api/auth/login/password',{phone,password,captcha:'WRNG',challengeId:fresh.challengeId})).statusCode).toBe(400);
    const expired=await client.challenge();await system.redis.expire(`${env.REDIS_KEY_PREFIX}:auth:challenge:${expired.challengeId}`,0);
    expect((await client.request('POST','/api/auth/login/password',{phone,password,captcha:'T3ST',challengeId:expired.challengeId})).statusCode).toBe(400);
    const consumed=await client.challenge(),body={phone,password,captcha:'T3ST',challengeId:consumed.challengeId};expect((await client.request('POST','/api/auth/login/password',body)).statusCode).toBe(200);expect((await client.request('POST','/api/auth/login/password',body)).statusCode).toBe(400);
  });
  test('[AUTH-04] 并发消费同一图形码只产生一次成功',async()=>{
    const client=new SessionClient(system.app,env.WEB_ORIGIN),challenge=await client.challenge();const responses=await Promise.all([1,2].map(()=>client.request('POST','/api/auth/login/password',{phone:otherPhone,password:otherPassword,captcha:'T3ST',challengeId:challenge.challengeId})));expect(responses.map(r=>r.statusCode).sort()).toEqual([200,400]);
  });
  test('[AUTH-05] 账号尝试达到阈值触发短时限制，无永久锁号',async()=>{
    const client=new SessionClient(system.app,env.WEB_ORIGIN),unused=testPhone();let status=0;for(let n=0;n<9;n++)status=(await client.login(unused,testPassword())).statusCode;expect(status).toBe(429);
    const keys=await system.redis.keys(`${env.REDIS_KEY_PREFIX}:auth:login-account:*`);expect(keys.length).toBeGreaterThan(0);const ttls=await Promise.all(keys.map(k=>system.redis.ttl(k)));expect(ttls.every(ttl=>ttl>0&&ttl<=60)).toBe(true);
  });
  test('[AUTH-06] 登出、闲置及绝对过期、管理员撤销会话',async()=>{
    for(const mode of ['logout','idle','absolute','revoke'] as const){const client=new SessionClient(system.app,env.WEB_ORIGIN);expect((await client.login(otherPhone,otherPassword)).statusCode).toBe(200);const me=(await client.request('GET','/api/auth/me')).json<{sessionId:string}>();
      if(mode==='logout')expect((await client.request('POST','/api/auth/logout',{})).statusCode).toBe(200);
      if(mode==='idle')await system.db.update(t.sessions).set({lastSeenAt:new Date(Date.now()-31*60000)}).where(eq(t.sessions.id,me.sessionId));
      if(mode==='absolute')await system.db.update(t.sessions).set({expiresAt:new Date(Date.now()-1000)}).where(eq(t.sessions.id,me.sessionId));
      if(mode==='revoke')expect((await client.request('POST','/api/admin/sessions/revoke',{userId:accountB.userId})).statusCode).toBe(200);
      expect((await client.request('GET','/api/auth/me')).statusCode).toBe(401);
    }
    expect((await other.login(otherPhone,otherPassword)).statusCode).toBe(200);
  },30000);
  test('[AUTH-07] 登录轮换旧会话，跨源写入拒绝且无外部重定向',async()=>{
    const client=new SessionClient(system.app,env.WEB_ORIGIN),p=testPhone(),pw=testPassword();await initializeAdmin(system.db,p,pw,'会话固定验证');expect((await client.login(p,pw)).statusCode).toBe(200);const old=client.cookies.studio_session;
    const again=await client.login(p,pw);expect(again.statusCode).toBe(200);expect(client.cookies.studio_session===old).toBe(false);expect(again.headers.location).toBeUndefined();
    expect((await system.app.inject({url:'/api/auth/me',headers:{cookie:`studio_session=${old}`}})).statusCode).toBe(401);
    expect((await system.app.inject({method:'POST',url:'/api/providers',payload:{},headers:{cookie:admin.cookie(),origin:'https://untrusted.invalid','x-studio-request':'1'}})).statusCode).toBe(403);
  });
  test('[AUTH-10] 管理员无固定默认密码、未伪造短信验证',async()=>{
    const [row]=await system.db.select().from(t.users).where(eq(t.users.id,account.userId));expect(row.verifiedAt).toBeNull();expect(row.passwordHash.startsWith('$argon2id$')).toBe(true);await expect(initializeAdmin(system.db,testPhone(),'short')).rejects.toThrow('12–128');
  });
  test('[ACL-01] 未登录 API、SSE、资产均由后端拒绝',async()=>{
    for(const url of ['/api/providers',`/api/runs/${randomUUID()}/events`,`/api/artifacts/${randomUUID()}`])expect((await system.app.inject({url})).statusCode).toBe(401);
  });
  test('[ACL-03] 普通成员可管理本人连接，但不能访问他人配置或管理员接口',async()=>{
    const provider=await member.request('POST','/api/providers',{name:'成员 Mock',protocol:'mock',baseUrl:mock.baseUrl});expect(provider.statusCode).toBe(200);
    const credential=await member.request('POST','/api/credentials',{providerId:provider.json().id,alias:'成员凭据',secret:'member-test-secret'});expect(credential.statusCode).toBe(200);
    const config={...deployment('video').config,name:'成员视频',providerId:provider.json().id,credentialId:credential.json().id};const model=await member.request('POST','/api/deployments',config);expect(model.statusCode).toBe(200);memberVideoDeploymentId=model.json().id;
    expect((await member.request('PATCH',`/api/credentials/${catalog.credentials[0].id}`,{enabled:false})).statusCode).toBe(404);expect((await member.request('POST','/api/admin/sessions/revoke',{})).statusCode).toBe(403);
  });
  test('[MODEL-02][KEY-01] 自定义厂商与首个凭据原子创建并立即可用于新增模型',async()=>{
    const alias=`自定义凭据 ${randomUUID().slice(0,6)}`,response=await admin.request('POST','/api/provider-connections/custom',{name:`自定义连接 ${randomUUID().slice(0,6)}`,protocol:'mock',baseUrl:mock.baseUrl,credentialAlias:alias,apiKey:'custom-provider-test-secret'});
    expect(response.statusCode).toBe(200);const value=response.json<{providerId:string;credentialId:string}>();expect(value).toMatchObject({providerId:expect.any(String),credentialId:expect.any(String)});expect(response.body).not.toContain('custom-provider-test-secret');
    const providers=await admin.request('GET','/api/providers'),credentials=await admin.request('GET','/api/credentials');expect(providers.json<{id:string}[]>().some(item=>item.id===value.providerId)).toBe(true);expect(credentials.json<{id:string;providerId:string;alias:string}[]>()).toEqual(expect.arrayContaining([expect.objectContaining({id:value.credentialId,providerId:value.providerId,alias})]));
  });
  test('[KEY-01][KEY-02][MODEL-01][CHAT-01][CHAT-03][USE-01][USE-03] 双模型经真实队列并发，选定Key与用量准确',async()=>{
    // 并发场景需要上游持续在途，避免几十毫秒Mock响应被远程DB调度抖动完全覆盖；重叠断言保持严格小于。
    first=await run(submit(`第一轮 [scenario:slow] ${randomUUID()}`, 'chat',true));expect(first.map(r=>r.status)).toEqual(['succeeded','succeeded']);
    expect(first.every(r=>r.text.includes('你好')&&!r.text.includes('�'))).toBe(true);
    const requests=mock.records.filter(r=>JSON.stringify(r.body).includes(first[0].snapshot.input)&&r.path.includes('/chat/completions'));expect(requests).toHaveLength(2);
    const keys=catalog.credentials.map(k=>decrypt(k.ciphertext,env.CREDENTIAL_ENCRYPTION_KEY));expect(new Set(requests.map(r=>r.headers.authorization)).size).toBe(2);expect(requests.every(r=>keys.some(k=>r.headers.authorization===`Bearer ${k}`))).toBe(true);
    expect(Math.max(...requests.map(r=>r.startedAt))).toBeLessThan(Math.min(...requests.map(r=>r.finishedAt??Infinity)));
    for(const r of first){expect(r.usage).toMatchObject({inputTokens:'1000',outputTokens:'500',totalTokens:'1500',cacheTokens:'200',totalSource:'reported'});expect(r.attempts?.[0].request).toBeTruthy();expect(keys.some(k=>JSON.stringify(r).includes(k))).toBe(false);}
    const publicKeys=await admin.request('GET','/api/credentials');expect(keys.some(k=>publicKeys.body.includes(k))).toBe(false);expect(first.map(r=>r.snapshot.parameters.temperature)).toEqual([0.2,0.8]);
  },60000);
  test('[CHAT-04] 重复双模型幂等提交仍只有两个逻辑运行与上游请求',async()=>{
    const input=submit(`幂等 ${randomUUID()}`,'chat',true);const [a,b]=await Promise.all([send(input),send(input)]);expect(a.map(r=>r.id).sort()).toEqual(b.map(r=>r.id).sort());await Promise.all(a.map(r=>terminal(r.id)));expect(mock.records.filter(r=>JSON.stringify(r.body).includes(input.input)&&r.path.includes('/chat/completions'))).toHaveLength(2);
    expect((await admin.request('POST','/api/runs',{...input,input:'不同输入'})).statusCode).toBe(409);
  },45000);
  test('[ACL-02][ASSET-04][SEC-02] 工作空间交叉访问拒绝，恶意筛选不绕过隔离',async()=>{
    expect((await member.request('GET',`/api/runs/${first[0].id}`)).statusCode).toBe(404);
    expect((await member.request('GET',`/api/runs/${first[0].id}/events`)).statusCode).toBe(404);
    for(const url of [`/api/runs/${first[0].id}`,`/api/conversations/${first[0].conversationId}`,`/api/runs/${first[0].id}/events`])expect((await other.request('GET',url)).statusCode).toBe(404);
    expect((await other.request('PATCH',`/api/credentials/${catalog.credentials[0].id}`,{enabled:false})).statusCode).toBe(404);
    const foreign=submit('越权');foreign.variants[0].deploymentId=catalogB.deployments[0].id;expect((await admin.request('POST','/api/runs',foreign)).statusCode).toBe(404);
    expect((await admin.request('GET',"/api/usage?providerId=%27%20OR%201%3D1")).statusCode).toBe(400);
    expect((await other.request('GET','/api/usage')).json().records).toHaveLength(0);
  });
  test('[CHAT-07][DEBUG-02] 第二轮上下文独立，A参数修改不影响B与历史',async()=>{
    expect(first[0].text).not.toBe(first[1].text);
    const next=submit('第二轮共同输入','chat',true,{conversationId:first[0].conversationId!});next.variants[0].parameters={temperature:1.1};const result=await run(next);
    for(const [i,r] of result.entries()){expect(r.snapshot.messages.map(m=>m.role)).toEqual(['user','assistant','user']);expect(r.snapshot.messages[1].content).toBe(first[i].text);expect(r.snapshot.parameters.temperature).toBe(i===0?1.1:0.8);}
    expect((await system.service.runView(account.workspaceId,first[0].id)).snapshot.parameters.temperature).toBe(0.2);
  },45000);
  test('[CHAT-02][CHAT-05][CHAT-06][CHAT-08] 慢流中拒绝下一轮；单侧停止与重试，B继续',async()=>{
    const slow=await cloneDeployment('mock-slow');const input=submit(`停止 ${randomUUID()}`,'chat',true);input.variants[0].deploymentId=slow.id;const created=await send(input);
    expect((await admin.request('POST','/api/runs',submit('过早下一轮','chat',true,{conversationId:created[0].conversationId!}))).statusCode).toBe(409);
    expect((await admin.request('POST',`/api/runs/${created[0].id}/cancel`,{})).statusCode).toBe(200);const completed=await Promise.all(created.map(r=>terminal(r.id)));expect(completed[0].status).toBe('cancelled');expect(completed[1].status).toBe('succeeded');
    const retry=(await admin.request('POST',`/api/runs/${created[0].id}/retry`,{})).json<RunView>();expect(retry.attemptId).not.toBe(created[0].attemptId);expect((await terminal(retry.id)).status).toBe('succeeded');expect((await system.service.runView(account.workspaceId,created[1].id)).attempts).toHaveLength(1);
  },60000);
  test('[CHAT-05][DEBUG-04][USE-04] 一侧500和缺失usage保留真实状态，另一侧仍完成',async()=>{
    const fail=await cloneDeployment('mock-fail'),missing=await cloneDeployment('mock-missing-usage');const input=submit(`独立错误 ${randomUUID()}`,'chat',true);input.variants[0].deploymentId=fail.id;input.variants[1].deploymentId=missing.id;const result=await run(input);expect(result[0].status).toBe('failed');expect(result[1].status).toBe('succeeded');expect(result[1].usage).toBeNull();
    const usage=(await admin.request('GET','/api/usage')).json();expect(usage.summary.unknown).toBeGreaterThan(0);
  },45000);
  test('[CHAT-02] 中途断流保存部分文本且标记中断',async()=>{
    const d=await cloneDeployment('mock-disconnect');const input=submit('断流');input.variants[0].deploymentId=d.id;const [r]=await run(input);expect(r.status).toBe('interrupted');expect(r.text.length).toBeGreaterThan(0);
  },30000);
  test('[CHAT-09][MODEL-03] 修改模型配置只改变后续分支，历史版本保留',async()=>{
    const d=deployment('chat');const edited=await admin.request('PUT',`/api/deployments/${d.id}`,{...d.config,name:d.name,model:'mock-text-new',parameters:{temperature:0.6}});expect(edited.json().version).toBe(2);
    const [r]=await run(submit('变更之后'));expect(r.snapshot.deploymentVersion).toBe(2);expect(r.snapshot.model).toBe('mock-text-new');expect((await system.service.runView(account.workspaceId,first[0].id)).snapshot.model).toBe('mock-chat');
  },30000);
  test('[MODEL-02] 不支持temperature或视觉的模型由服务端拒绝',async()=>{
    const d=await cloneDeployment('mock-text',{}, {operations:['chat'],vision:false,cancel:false,parameters:[]});const input=submit('禁止参数');input.variants[0]={side:'A',deploymentId:d.id,parameters:{temperature:0.5}};expect((await admin.request('POST','/api/runs',input)).statusCode).toBe(400);
  });
  test('[PLAY-02][MODEL-02][CHAT-01][IMG-01] 真实MinIO视觉附件编码与图像编辑绑定',async()=>{
    const store=new AssetStore(system.db,env),sessionId=(await admin.request('POST','/api/asset-sessions',{kind:'conversation'})).json().id;
    try{const image=await store.put({accountId:account.userId,workspaceId:account.workspaceId,sessionId},png,'image/png','视觉输入.png');const input=submit(`视觉 ${randomUUID()}`,'chat',false,{assetSessionId:sessionId,attachments:[image.id]});const [r]=await run(input);expect(r.status).toBe('succeeded');const upstream=mock.records.find(rec=>JSON.stringify(rec.body).includes(input.input))!;expect(JSON.stringify(upstream.body)).toContain('data:image/png;base64,');
      const d=await cloneDeployment('mock-text',{}, {operations:['chat'],vision:false,cancel:false,parameters:[]});const denied=submit('非视觉拒绝','chat',false,{assetSessionId:sessionId,attachments:[image.id],conversationId:r.conversationId!});denied.variants[0].deploymentId=d.id;expect((await admin.request('POST','/api/runs',denied)).statusCode).toBe(400);
      const [edited]=await run(submit('图像编辑','image-edit',false,{assetSessionId:sessionId,attachments:[image.id]}));expect(edited.status).toBe('succeeded');expect(edited.artifacts?.length).toBeGreaterThan(0);expect(edited.snapshot.attachments).toEqual([image.id]);
    }finally{store.storage.close();}
  },45000);
  test('[KEY-03][KEY-04][SEC-03] 连通性提示能力边界、Key轮换与撤销生效',async()=>{
    const created=await admin.request('POST','/api/credentials',{providerId:catalog.providerId,alias:'生命周期验证',secret:testPassword()});const id=created.json().id;
    const connection=await admin.request('POST',`/api/credentials/${id}/test`,{});expect(connection.json()).toMatchObject({ok:true});expect(connection.json().message).toContain('不代表所有模型能力');
    const newSecret=testPassword();expect((await admin.request('PATCH',`/api/credentials/${id}`,{secret:newSecret})).statusCode).toBe(200);const [saved]=await system.db.select().from(t.credentials).where(eq(t.credentials.id,id));expect(decrypt(saved.ciphertext,env.CREDENTIAL_ENCRYPTION_KEY)===newSecret).toBe(true);
    const d=(await admin.request('POST','/api/deployments',{...deployment('chat').config,name:'撤销测试',credentialId:id})).json().id;expect((await admin.request('PATCH',`/api/credentials/${id}`,{revoke:true})).statusCode).toBe(200);const input=submit('禁止撤销凭据调用');input.variants[0].deploymentId=d;expect((await admin.request('POST','/api/runs',input)).statusCode).toBe(400);expect((await admin.request('PATCH',`/api/credentials/${id}`,{enabled:true})).statusCode).toBe(409);
  });
  test('[USE-02][USE-03][USE-05] 重复、乱序、最终更正保持一份当前用量与更正链',async()=>{
    const [attempt]=await system.db.select().from(t.attempts).where(eq(t.attempts.id,first[0].attemptId));
    const original={prompt_tokens:1000,completion_tokens:500,total_tokens:1500,prompt_tokens_details:{cached_tokens:200}},corrected={...original,completion_tokens:600,total_tokens:1600};
    await engine.usage(attempt,original,'mock','integration-initial',10);await engine.usage(attempt,corrected,'mock','integration-final',30);await engine.usage(attempt,corrected,'mock','integration-final',30);await engine.usage(attempt,original,'mock','integration-late',20);
    const r=await system.service.runView(account.workspaceId,first[0].id);expect(r.usage).toMatchObject({totalTokens:'1600',outputTokens:'600',cacheTokens:'200'});const events=await system.db.select().from(t.usageEvents).where(and(eq(t.usageEvents.attemptId,attempt.id),inArray(t.usageEvents.eventId,['integration-initial','integration-final','integration-late'])));expect(events).toHaveLength(3);expect(events.find(e=>e.revision===30)?.usage.raw).toEqual(corrected);
  });
  test('[USE-02] 同eventId的高版本更正保留父事件和精确总量',async()=>{
    const [attempt]=await system.db.select().from(t.attempts).where(eq(t.attempts.id,first[1].attemptId));const initial={prompt_tokens:1000,completion_tokens:500,total_tokens:1500},final={prompt_tokens:1000,completion_tokens:600,total_tokens:1600};await engine.usage(attempt,initial,'mock','same-event',100);await engine.usage(attempt,final,'mock','same-event',101);await engine.usage(attempt,final,'mock','same-event',101);const events=await system.db.select().from(t.usageEvents).where(eq(t.usageEvents.attemptId,attempt.id));const base=events.find(e=>e.eventId==='same-event')!,corrections=events.filter(e=>e.correctionOf===base.id);expect(corrections).toHaveLength(1);expect(corrections[0].usage.totalTokens).toBe('1600');expect((await system.service.runView(account.workspaceId,first[1].id)).usage?.totalTokens).toBe('1600');
  });
  test('[PLAY-01] 实验保存与重新提交保留输入、参数和独立结果',async()=>{
    const snapshot=submit(`实验 ${randomUUID()}`,'chat',true,{mode:'experiment'});const saved=await admin.request('POST','/api/experiments',{name:'集成可重放快照',snapshot});expect(saved.statusCode).toBe(200);const rows=(await admin.request('GET','/api/experiments')).json<{id:string;snapshot:Submit}[]>();const found=rows.find(e=>e.id===saved.json().id)!;expect(found.snapshot).toEqual(snapshot);
    const [current]=await system.db.select().from(t.deployments).where(eq(t.deployments.id,deployment('chat').id));expect((await admin.request('PUT',`/api/deployments/${current.id}`,{...current.config,model:'mock-after-frozen'})).statusCode).toBe(200);
    const replay=await run({...found.snapshot,experimentId:found.id,idempotencyKey:randomUUID()});expect(replay).toHaveLength(2);expect(replay.every(r=>r.status==='succeeded')).toBe(true);expect(replay[0].snapshot.model).toBe(current.config.model);expect(replay[0].snapshot.deploymentVersion).toBe(current.version);
  },45000);
  test('[IMG-01][IMG-02][ASSET-04] 图像资产真实保存和刷新下载，错误数量拒绝',async()=>{
    const [r]=await run(submit('两张图片','image'));expect(r.status).toBe('succeeded');expect(r.artifacts).toHaveLength(2);expect(r.usage).toMatchObject({images:'2',unitSources:{images:'response.data.length'}});expect(r.usage?.raw).toBeNull();
    for(const a of r.artifacts!){const download=await admin.request('GET',`/api/artifacts/${a.id}?download=1`);expect(download.statusCode).toBe(200);expect(download.headers['content-type']).toContain('image/png');expect((await other.request('GET',`/api/artifacts/${a.id}`)).statusCode).toBe(404);}
    const bad=submit('错误数量','image');bad.variants[0].parameters={n:5};expect((await admin.request('POST','/api/runs',bad)).statusCode).toBe(400);
  },45000);
  test('[IMG-03] 百炼异步图像成功后按原生终态归档且不误走视频地址',async()=>{
    const base=deployment('image').config,id=randomUUID(),root=mock.baseUrl.replace(/\/v1$/,''),config:DeploymentInput={...base,name:`百炼图像回归 ${randomUUID().slice(0,6)}`,model:'qwen-image-3.0-pro',endpointConfig:{image:{adapter:'dashscope-image',addressMode:'full-url',requestUrl:`${root}/api/v1/services/aigc/image-generation/generation`,statusUrlTemplate:`${root}/api/v1/tasks/{taskId}`,timeoutMs:120000}}};
    await system.db.transaction(async tx=>{await tx.insert(t.deployments).values({id,workspaceId:account.workspaceId,ownerUserId:account.userId,providerId:config.providerId,credentialId:config.credentialId,name:config.name,version:1,config,enabled:true});await tx.insert(t.deploymentVersions).values({id:randomUUID(),workspaceId:account.workspaceId,deploymentId:id,version:1,config});});
    const input=submit(`百炼图像终态 ${randomUUID()}`,'image');input.variants[0].deploymentId=id;input.variants[0].parameters={};const [result]=await run(input);
    expect(result.status).toBe('succeeded');expect(result.error).toBeNull();expect(result.artifacts).toHaveLength(1);expect(result.artifacts?.[0]).toMatchObject({mime:'image/png',status:'ready'});expect(result.usage).toMatchObject({images:'1',unitSources:{images:'response.output_image_count'},raw:{output_image_count:1}});
    const request=mock.records.find(record=>record.path.endsWith('/api/v1/services/aigc/image-generation/generation')&&JSON.stringify(record.body).includes(input.input))!,job=[...mock.jobs.values()].find(item=>item.requestId===request.id)!;expect(job.status).toBe('SUCCEEDED');expect(mock.records.some(record=>record.path===`/v1/videos/${job.id}/content`)).toBe(false);
  },45000);
  test('[VID-04] 百炼异步视频结果按视频类型归档到 MinIO',async()=>{
    const base=deployment('video').config,id=randomUUID(),root=mock.baseUrl.replace(/\/v1$/,''),config:DeploymentInput={...base,name:`百炼视频回归 ${randomUUID().slice(0,6)}`,model:'wan2.7-t2v',endpointConfig:{video:{adapter:'dashscope-video',addressMode:'full-url',requestUrl:`${root}/api/v1/services/aigc/video-generation/video-synthesis`,statusUrlTemplate:`${root}/api/v1/tasks/{taskId}`,timeoutMs:120000}}};
    await system.db.transaction(async tx=>{await tx.insert(t.deployments).values({id,workspaceId:account.workspaceId,ownerUserId:account.userId,providerId:config.providerId,credentialId:config.credentialId,name:config.name,version:1,config,enabled:true});await tx.insert(t.deploymentVersions).values({id:randomUUID(),workspaceId:account.workspaceId,deploymentId:id,version:1,config});});
    const input=submit(`百炼视频终态 ${randomUUID()}`,'video');input.variants[0].deploymentId=id;input.variants[0].parameters={seconds:'4'};const [result]=await run(input);
    expect(result.status).toBe('succeeded');expect(result.error).toBeNull();expect(result.artifacts).toHaveLength(1);expect(result.artifacts?.[0]).toMatchObject({mime:'video/mp4',status:'ready',category:'videos'});
  },45000);
  test('[AUD-01][AUD-02] TTS资产与ASR转写由真实Worker和文件串联',async()=>{
    const [tts]=await run(submit('语音合成测试','tts'));expect(tts.status).toBe('succeeded');expect(tts.artifacts).toHaveLength(1);expect(tts.artifacts![0].mime).toMatch(/^audio\//);const [asr]=await run(submit('转写此音频','asr',false,{attachments:[tts.artifacts![0].id]}));expect(asr.status).toBe('succeeded');expect(asr.text.length).toBeGreaterThan(0);expect(asr.snapshot.attachments).toEqual([tts.artifacts![0].id]);
  },45000);
  test('[STO-09][STO-11][IMG-01] 配额失败保留完整图片缓存，释放容量后仅重试归档',async()=>{
    await engine.close();const store=new AssetStore(system.db,env),access={accountId:account.userId,workspaceId:account.workspaceId},sessionId=(await admin.request('POST','/api/asset-sessions',{kind:'experiment'})).json().id;
    const blocker=await store.put({...access,sessionId},png,'image/png','本轮容量占用.png'),rows=await system.db.select().from(t.artifacts).where(and(eq(t.artifacts.accountId,account.userId),isNull(t.artifacts.deletedAt))),budget=rows.filter(row=>['ready','uploading'].includes(row.status)).reduce((sum,row)=>sum+row.size,0),limitedEnv={...env,ASSET_ACCOUNT_MAX_BYTES:budget},limited=new AssetStore(system.db,limitedEnv);
    engine=new Engine(system.db,limitedEnv);await engine.start();try{const input=submit(`容量归档 ${randomUUID()}`,'image');input.variants[0].parameters={n:1};const [result]=await run(input);expect(result.status).toBe('succeeded');expect(result.result).toMatchObject({generationStatus:'succeeded',assetStatus:'archive_failed'});expect(result.artifacts).toHaveLength(1);const id=result.artifacts![0].id,row=await store.record(access,id);expect(row).toMatchObject({status:'archive_failed',size:png.length,sha256:sha256(png)});expect(sha256(await readFile(store.cachePath(id)))).toBe(row.sha256);await expect(store.storage.head(row.objectKey!)).rejects.toThrow();await store.delete(access,blocker.id);const restored=await limited.retryCached(access,id);expect(restored.id).toBe(id);expect(restored.status).toBe('ready');expect((await store.get(access,id)).bytes).toEqual(png);expect(mock.records.filter(record=>record.path==='/v1/images/generations'&&JSON.stringify(record.body).includes(input.input))).toHaveLength(1);
    }finally{await engine.close();store.storage.close();limited.storage.close();engine=new Engine(system.db,env);await engine.start();}
  },45000);
  test('[STO-09][VID-01] 视频配额失败标记生成成功并停止查单，仅原资产重试恢复',async()=>{
    await engine.close();engine=new Engine(system.db,{...env,ASSET_ACCOUNT_MAX_BYTES:1});await engine.start();const store=new AssetStore(system.db,env),access={accountId:account.userId,workspaceId:account.workspaceId};
    try{const input=submit(`视频配额 ${randomUUID()}`,'video'),[result]=await run(input);expect(result.status).toBe('succeeded');expect(result.result).toMatchObject({generationStatus:'succeeded',assetStatus:'archive_failed'});const asset=result.artifacts!.find(item=>item.status==='archive_failed')!;expect(asset).toBeTruthy();const row=await store.record(access,asset.id);expect(row.size).toBeGreaterThan(0);expect(sha256(await readFile(store.cachePath(row.id)))).toBe(row.sha256);const calls=mock.records.length;await engine.tick();await delay(1500);expect(mock.records.length).toBe(calls);expect((await store.retryCached(access,asset.id)).status).toBe('ready');expect(mock.records.length).toBe(calls);expect(mock.records.filter(record=>record.path==='/v1/videos'&&JSON.stringify(record.body).includes(input.input))).toHaveLength(1);
    }finally{await engine.close();store.storage.close();engine=new Engine(system.db,env);await engine.start();}
  },45000);
  test('[VID-01][VID-03] 视频提交标识落库、查单完成与资产可下载',async()=>{
    const [created]=await send(submit('视频测试','video'));let job:string|null=null;for(let n=0;n<100;n++){const r=await system.service.runView(account.workspaceId,created.id);job=r.attempts?.[0].providerJobId??null;if(job)break;await delay(100);}expect(job).toBeTruthy();const cancel=await admin.request('POST',`/api/runs/${created.id}/cancel`,{});expect([200,409]).toContain(cancel.statusCode);const done=await terminal(created.id,45000);expect(done.status).toBe('succeeded');expect(done.artifacts?.[0].mime).toBe('video/mp4');expect(done.usage?.videoSeconds).toBe('4');expect(done.usage?.raw).toEqual({video_seconds:'4'});expect(done.usage?.unitSources).toEqual({videoSeconds:'response.seconds'});
    const configured=await admin.request('POST','/api/deployments',{...deployment('video').config,name:'视频失败用量验证',model:'mock-video-failed'});expect(configured.statusCode).toBe(200);const failedInput=submit('失败任务也记录厂商usage','video');failedInput.variants[0].deploymentId=configured.json().id;const [failed]=await run(failedInput);expect(failed.status).toBe('failed');expect(failed.usage?.videoSeconds).toBe('4');expect(failed.usage?.totalTokens).toBeNull();expect(failed.artifacts).toHaveLength(0);
  },60000);
  test('[VID-02][VID-01] 视频响应丢失标记未知，人工关联只查单且不重发',async()=>{
    const baseline=submit(`任务归属冲突基线 ${randomUUID()}`,'video');await run(baseline);const previousRequest=mock.records.find(r=>r.path==='/v1/videos'&&JSON.stringify(r.body).includes(baseline.input))!,previous=[...mock.jobs.values()].find(j=>j.requestId===previousRequest.id);expect(previous?.status).toBe('completed');
    const input=submit(`响应丢失 [scenario:video-unknown] ${randomUUID()}`,'video');const [unknown]=await run(input);expect(unknown.status).toBe('submitting_unknown');expect((await admin.request('POST',`/api/runs/${unknown.id}/retry`,{})).statusCode).toBe(409);
    const request=mock.records.find(r=>r.path==='/v1/videos'&&JSON.stringify(r.body).includes(input.input))!;const job=[...mock.jobs.values()].find(j=>j.requestId===request.id)!;expect(job).toBeTruthy();
    const evidence={ownershipConfirmed:true,ownershipEvidence:'本轮本地 Mock 内存请求记录与上游任务 ID 已逐项核对'};
    expect((await admin.request('POST',`/api/runs/${unknown.id}/reconcile`,{providerJobId:previous!.id,...evidence})).statusCode).toBe(409);
    const linked=await admin.request('POST',`/api/runs/${unknown.id}/reconcile`,{providerJobId:job.id,...evidence});expect(linked.statusCode).toBe(200);expect((await terminal(unknown.id,45000)).status).toBe('succeeded');expect(mock.records.filter(r=>r.path==='/v1/videos'&&JSON.stringify(r.body).includes(input.input))).toHaveLength(1);
    const memberInput=submit(`成员核对限制 [scenario:video-unknown] ${randomUUID()}`,'video');memberInput.variants[0].deploymentId=memberVideoDeploymentId;const [memberRun]=await send(memberInput,member);await terminal(memberRun.id);expect((await member.request('POST',`/api/runs/${memberRun.id}/reconcile`,{providerJobId:job.id,...evidence})).statusCode).toBe(403);
  },60000);
  test('[ASSET-03] 过期结果URL保留归档失败，恢复URL后仅重试保存',async()=>{
    const input=submit(`过期结果 [scenario:expired-asset] ${randomUUID()}`,'image');const [failed]=await run(input);expect(failed.status).toBe('succeeded');expect(failed.usage?.images).toBe('2');const asset=failed.artifacts?.find(a=>a.status==='archive_failed');expect(asset).toBeTruthy();expect((await admin.request('GET',`/api/artifacts/${asset!.id}`)).statusCode).toBe(409);expect((await admin.request('POST',`/api/artifacts/${asset!.id}/retry`,{})).statusCode).toBe(502);
    await system.db.update(t.artifacts).set({remoteSource:{url:encrypt('http://127.0.0.1:4319/assets/image.png',env.CREDENTIAL_ENCRYPTION_KEY),error:null}}).where(eq(t.artifacts.id,asset!.id));const retry=await admin.request('POST',`/api/artifacts/${asset!.id}/retry`,{});expect(retry.statusCode).toBe(200);expect(retry.json().id).toBe(asset!.id);expect(retry.json().status).toBe('ready');expect(mock.records.filter(r=>r.path==='/v1/images/generations'&&JSON.stringify(r.body).includes(input.input))).toHaveLength(1);
  },45000);
  test('[VEC-01][VEC-02] 向量索引维度、相似度和重排原文对应',async()=>{
    const documents=['春天的花','夏天的雨','冬天的雪'];const [embedding]=await run(submit('向量','embedding',false,{documents}));expect(embedding.status).toBe('succeeded');const e=embedding.result as {dimensions:number;vectors:number[][];inputs:string[];similarity:number[][]};expect(e.dimensions).toBe(3);expect(e.vectors).toHaveLength(3);expect(e.inputs).toEqual(documents);expect(e.similarity[0][0]).toBeCloseTo(1);
    const [rerank]=await run(submit('雨','rerank',false,{documents}));expect(rerank.status).toBe('succeeded');const results=rerank.result as {index:number;document:string;score:number}[];expect(results).toHaveLength(2);for(const result of results)expect(result.document).toBe(documents[result.index]);
    for(const top_n of [0,documents.length+1]){const invalid=submit('无效重排','rerank',false,{documents});invalid.variants[0].parameters={top_n};expect((await admin.request('POST','/api/runs',invalid)).statusCode).toBe(400);}
    expect((await admin.request('POST','/api/runs',submit('文档超限','rerank',false,{documents:Array.from({length:101},()=> '超限文档')}))).statusCode).toBe(400);
  },45000);
  test('[ASSET-01] 文件内容、伪MIME和路径穿越实际存储层拒绝',async()=>{
    const store=new AssetStore(system.db,env),session=(await admin.request('POST','/api/asset-sessions',{kind:'experiment'})).json().id,owner={accountId:account.userId,workspaceId:account.workspaceId,sessionId:session};
    try{await expect(store.put(owner,Buffer.from('<script>alert(1)</script>'),'image/png','fake.png')).rejects.toThrow();await expect(store.prepare(owner,'image/png','png','../escape.png')).rejects.toThrow('名称');await expect(store.put(owner,Buffer.alloc(0),'image/png','empty.png')).rejects.toThrow();}finally{store.storage.close();}
  });
  test('[USE-06][USE-07][DEBUG-03] 用量筛选、CSV与脱敏调试数据不包含金额和秘密',async()=>{
    const filtered=await admin.request('GET',`/api/usage?credentialId=${catalog.credentials[0].id}`);expect(filtered.statusCode).toBe(200);expect(filtered.json().records.every((r:{credentialId:string})=>r.credentialId===catalog.credentials[0].id)).toBe(true);
    const csv=await admin.request('GET','/api/usage/export');expect(csv.statusCode).toBe(200);expect(csv.body).toContain('输入 Token');expect(/费用|余额|汇率|USD|CNY/.test(csv.body)).toBe(false);expect(catalog.credentials.some(c=>csv.body.includes(decrypt(c.ciphertext,env.CREDENTIAL_ENCRYPTION_KEY)))).toBe(false);
  });
  test('[CHAT-10] SSE按Last-Event-ID恢复，不重复旧事件',async()=>{
    const rows=await system.db.select().from(t.runEvents).where(eq(t.runEvents.runId,first[0].id));expect(rows.length).toBeGreaterThan(1);const cursor=rows[0].id;
    const controller=new AbortController();const response=await fetch(`${address}/api/runs/${first[0].id}/events`,{headers:{cookie:admin.cookie(),'last-event-id':String(cursor)},signal:controller.signal});expect(response.status).toBe(200);const reader=response.body!.getReader();let data='';while(!data.includes('\n\n')){const chunk=await reader.read();data+=new TextDecoder().decode(chunk.value);}controller.abort();await reader.cancel().catch(()=>{});const ids=[...data.matchAll(/^id: (\d+)$/gm)].map(m=>Number(m[1]));expect(ids.length).toBeGreaterThan(0);expect(ids.every(id=>id>cursor)).toBe(true);expect(new Set(ids).size).toBe(ids.length);
  });
  test('[SEC-04] 厂商tool_call仅存储展示，不执行外部工具',async()=>{
    const d=await cloneDeployment('mock-tools');const input=submit('工具调用只展示');input.variants[0].deploymentId=d.id;const [r]=await run(input);expect(r.status).toBe('succeeded');expect((r.result as {execution:string}).execution).toContain('未执行工具');
  },30000);
  test('[JOB-02][JOB-03] 重复执行终态Attempt不再请求上游',async()=>{
    const before=mock.records.length;await Promise.all([engine.process(first[0].attemptId),engine.process(first[0].attemptId)]);expect(mock.records.length).toBe(before);expect((await system.service.runView(account.workspaceId,first[0].id)).status).toBe('succeeded');
  });
  test('[JOB-05][USE-04] 429严格退避三次耗尽，每个Attempt的usage独立保留',async()=>{
    const d=await cloneDeployment('mock-429'),input=submit(`限流耗尽 ${randomUUID()}`);input.variants[0].deploymentId=d.id;const [result]=await run(input);expect(result.status).toBe('failed');expect(result.attempts).toHaveLength(3);
    const calls=mock.records.filter(record=>record.path.includes('/chat/completions')&&JSON.stringify(record.body).includes(input.input));expect(calls).toHaveLength(3);for(let i=1;i<calls.length;i++)expect(calls[i].startedAt-calls[i-1].startedAt).toBeGreaterThanOrEqual(1000);
    const attempts=await system.db.select().from(t.attempts).where(eq(t.attempts.runId,result.id));expect(attempts.every(a=>a.status==='failed'&&a.usage?.totalTokens==='3')).toBe(true);const events=await system.db.select().from(t.runEvents).where(eq(t.runEvents.runId,result.id));const limited=events.filter(event=>event.type==='provider.rate_limited');expect(limited).toHaveLength(2);expect(limited.map(event=>event.data)).toEqual([expect.objectContaining({retryNumber:1,maxRetries:2,delayMs:1000}),expect.objectContaining({retryNumber:2,maxRetries:2,delayMs:1000})]);expect(events.filter(event=>event.type==='provider.retry_exhausted')).toHaveLength(1);
  },30000);
  test('[JOB-05][USE-04] 429一次后成功，保留拒绝与成功两份用量及可见队列权限',async()=>{
    const d=await cloneDeployment('mock-429-once'),input=submit(`限流恢复 ${randomUUID()}`);input.variants[0].deploymentId=d.id;const [result]=await run(input);expect(result.status).toBe('succeeded');expect(result.attempts).toHaveLength(2);
    const calls=mock.records.filter(record=>record.path.includes('/chat/completions')&&JSON.stringify(record.body).includes(input.input));expect(calls).toHaveLength(2);expect(calls[1].startedAt-calls[0].startedAt).toBeGreaterThanOrEqual(1000);const rows=await system.db.select().from(t.attempts).where(eq(t.attempts.runId,result.id));expect(rows.find(a=>a.status==='failed')?.usage?.totalTokens).toBe('3');expect(rows.find(a=>a.status==='succeeded')?.usage?.totalTokens).toBe('1500');
    const response=await admin.request('GET','/api/system/queue');expect(response.statusCode).toBe(200);expect(response.json()).toMatchObject({undeliveredOutbox:expect.any(Number)});expect((await member.request('GET','/api/system/queue')).statusCode).toBe(403);expect((await system.app.inject({url:'/api/system/queue'})).statusCode).toBe(401);
    const usage=await admin.request('GET',`/api/usage?deploymentId=${d.id}&providerId=${catalog.providerId}`);expect(usage.json().records).toHaveLength(2);expect(usage.json().summary.totalTokens).toBe('1503');expect(usage.json().series.reduce((sum:bigint,row:{totalTokens:string})=>sum+BigInt(row.totalTokens),0n)).toBe(1503n);
  },30000);
  test('[JOB-03] Worker遗失执行租约恢复未知状态，禁止付费请求重发',async()=>{
    await engine.close();const input=submit(`租约恢复 ${randomUUID()}`),[r]=await send(input);await system.db.update(t.attempts).set({status:'running',startedAt:new Date(Date.now()-60000),leaseUntil:new Date(Date.now()-1000)}).where(eq(t.attempts.id,r.attemptId));await system.db.update(t.runs).set({status:'running'}).where(eq(t.runs.id,r.id));engine=new Engine(system.db,env);await engine.start();const result=await terminal(r.id);expect(result.status).toBe('submitting_unknown');expect(mock.records.filter(record=>JSON.stringify(record.body).includes(input.input))).toHaveLength(0);
  },30000);
  test('[JOB-01][JOB-04] 自有队列客户端故障后Outbox可恢复，不改共享服务',async()=>{
    await engine.close();const failed=new Engine(system.db,env);await failed.queue.close();const [queued]=await send(submit(`补投 ${randomUUID()}`));await expect(failed.tick()).rejects.toThrow();const [pending]=await system.db.select().from(t.outbox).where(eq(t.outbox.attemptId,queued.attemptId));expect(pending.deliveredAt).toBeNull();
    engine=new Engine(system.db,env);await engine.start();const completed=await terminal(queued.id);expect(completed.status).toBe('succeeded');expect(mock.records.filter(r=>JSON.stringify(r.body).includes(queued.snapshot.input)&&r.path.includes('/chat/completions'))).toHaveLength(1);
    await system.db.update(t.attempts).set({status:'submitting_unknown'}).where(eq(t.attempts.id,queued.attemptId));const before=mock.records.length;await engine.tick();await delay(800);expect(mock.records.length).toBe(before);await system.db.update(t.attempts).set({status:'succeeded'}).where(eq(t.attempts.id,queued.attemptId));
  },60000);
  test('[OPS-02] Worker优雅重启后readiness正常且终态不重放',async()=>{
    await engine.close();engine=new Engine(system.db,env);await engine.start();const before=mock.records.length;await delay(1000);expect(mock.records.length).toBe(before);expect((await admin.request('GET','/api/ready')).statusCode).toBe(200);
  },30000);
  test('[JOB-02] 已入队但Outbox未标记的崩溃边界重投仍只执行一次',async()=>{
    await engine.close();const input=submit(`入队后崩溃 ${randomUUID()}`),[r]=await send(input);const dispatcher=new Engine(system.db,env);
    try{const [row]=await system.db.select().from(t.outbox).where(eq(t.outbox.attemptId,r.attemptId));await dispatcher.queue.add(row.kind,{attemptId:r.attemptId},{jobId:row.id,attempts:1});expect((await system.db.select().from(t.outbox).where(eq(t.outbox.id,row.id)))[0].deliveredAt).toBeNull();await dispatcher.tick();expect(await dispatcher.queue.getJob(row.id)).toBeTruthy();}finally{await dispatcher.close();}
    engine=new Engine(system.db,env);await engine.start();expect((await terminal(r.id)).status).toBe('succeeded');expect(mock.records.filter(record=>record.path.includes('/chat/completions')&&JSON.stringify(record.body).includes(input.input))).toHaveLength(1);
  },45000);
  test('[JOB-04] 仅删除本轮明确队列job后从MySQL对账恢复且不重复生成',async()=>{
    await engine.close();const input=submit(`单任务丢失 ${randomUUID()}`),[r]=await send(input),dispatcher=new Engine(system.db,env);
    try{await dispatcher.tick();const [row]=await system.db.select().from(t.outbox).where(eq(t.outbox.attemptId,r.attemptId));const job=await dispatcher.queue.getJob(row.id);expect(job).toBeTruthy();expect(job!.data.attemptId).toBe(r.attemptId);await job!.remove();expect(await dispatcher.queue.getJob(row.id)).toBeUndefined();const old=new Date(Date.now()-30000);await system.db.update(t.outbox).set({deliveredAt:old}).where(eq(t.outbox.id,row.id));await system.db.update(t.attempts).set({createdAt:old}).where(eq(t.attempts.id,r.attemptId));await dispatcher.tick();const repaired=await system.db.select().from(t.outbox).where(eq(t.outbox.attemptId,r.attemptId));expect(repaired).toHaveLength(2);expect(repaired.some(item=>item.deliveredAt===null)).toBe(true);}finally{await dispatcher.close();}
    engine=new Engine(system.db,env);await engine.start();expect((await terminal(r.id)).status).toBe('succeeded');expect(mock.records.filter(record=>record.path.includes('/chat/completions')&&JSON.stringify(record.body).includes(input.input))).toHaveLength(1);
  },45000);
});
