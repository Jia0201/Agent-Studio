import sharp from 'sharp';
import { AssetStore } from '../../packages/domain/assets';
import { randomBytes, randomUUID } from 'node:crypto';
import { spawn, type ChildProcess } from 'node:child_process';
import { createServer } from 'node:net';
import { mkdir, writeFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import { afterAll, afterEach, beforeAll, describe, expect, it } from 'vitest';
import { and, eq } from 'drizzle-orm';
import { Queue } from 'bullmq';
import { chromium, expect as browserExpect } from '@playwright/test';
import { createServer as createViteServer } from 'vite';
import { loadEnvironment } from '../../scripts/cli';
import * as t from '../../packages/database/index';
import { createApp } from '../../apps/api/server';
import { AgentApiKeyRepository } from '../../packages/domain/agent-api-keys';
import { AgentEngine } from '../../apps/worker/agent-engine';
import { encrypt, hmac } from '../../packages/domain/security';
import { agentApplicationHash } from '../../packages/domain/agent-applications';
import { redisOptions, type Env } from '../../packages/domain/env';
import type { AgentApplicationDetail } from '../../packages/contracts/agent/applications';
import type { AgentRunView } from '../../packages/contracts/agent/executions';
import type { AgentEvent } from '../../packages/contracts/agent';
import { startAgentModelServer } from '../fixtures/agent-model-server';

// 真实平台HTTP + 独立Python进程 + BullMQ + 获准隔离测试库。
// 唯一Mock边界是4319厂商HTTP，不替换仓储、运行服务或AgentScope对象。
const scope = { workspaceId: randomUUID(), userId: randomUUID() };
const identity = randomUUID();
const secret = randomBytes(32).toString('hex');
const env: Env = { ...loadEnvironment(true), MYSQL_CONNECTION_LIMIT: 4, MYSQL_API_CONNECTION_LIMIT:4, MYSQL_WORKER_CONNECTION_LIMIT:2,
  MOCK_PROVIDER_ENABLED: true,
  REDIS_KEY_PREFIX: `ai-studio:test:agent-${identity.slice(0, 8)}`,
  AGENT_RUNTIME_ENABLED: true, AGENT_RUNTIME_AUTH_KEY: randomBytes(32).toString('hex'),
  AGENT_CONTROL_PLANE_KEY: randomBytes(32).toString('hex'),
  // 本地源码测试构建身份，不冒充Docker镜像摘要。
  AGENT_RUNTIME_IMAGE_DIGEST: `sha256:${'c'.repeat(64)}`,
};
const { db, pool } = t.connectDatabase(env);
let api: Awaited<ReturnType<typeof createApp>>['app'];
let worker: AgentEngine;
let runtime: ChildProcess;
let model: Awaited<ReturnType<typeof startAgentModelServer>>;
let apiUrl = '';
const cookieToken = randomBytes(32).toString('hex');
const headers = { 'Content-Type': 'application/json', 'x-studio-request': '1', origin: env.WEB_ORIGIN, cookie: `studio_session=${cookieToken}` };
const providerId = randomUUID(), credentialId = randomUUID(), deploymentId = randomUUID();
const iconAssets:string[]=[];
const proof: { runId: string; status: string; events: string[] }[] = [];

afterEach(async()=>{
  await mkdir('output/agent-core',{recursive:true});
  const runs=await Promise.all(proof.map(async run=>{
    const {items}=await json<{items:AgentEvent[]}>(`/api/agent-runs/${run.runId}/events?after=0`);
    return {...run,memberInstanceIds:[...new Set(items.flatMap(event=>event.instanceId?[event.instanceId]:[]))],callIds:[...new Set(items.flatMap(event=>event.spanId?[event.spanId]:[]))],serviceEntries:[...new Set(items.flatMap(event=>typeof event.payload.serviceEntry==='string'?[event.payload.serviceEntry]:[]))],toolResults:items.filter(event=>event.eventType==='tool.operation.succeeded').map(event=>event.payload),eventEvidence:items};
  }));
  await writeFile(`output/agent-core/official-service-${identity}.json`,JSON.stringify({mode:'controlled-provider-real-official-service-remote-test-storage',framework:'agentscope',version:'2.0.8',live:'NOT RUN',docker:'NOT RUN',runs,requestCount:model?.requests.length??0},null,2));
},30000);

async function vacantPort() {
  const server = createServer();
  await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve));
  const port = (server.address() as { port: number }).port;
  await new Promise<void>((resolve, reject) => server.close(error => error ? reject(error) : resolve()));
  return port;
}
async function json<T>(path: string, method = 'GET', body?: unknown, extra: Record<string, string> = {}): Promise<T> {
  const response = await fetch(apiUrl + path, { method, signal:AbortSignal.timeout(45000), headers: { ...headers, ...extra }, body: body === undefined ? undefined : JSON.stringify(body) });
  const result = await response.json();
  if (!response.ok) throw new Error(`${method} ${path}: ${response.status} ${JSON.stringify(result)}`);
  return result as T;
}
async function waitTerminal(id: string) {
  const deadline = Date.now() + 120_000;
  while (Date.now() < deadline) {
    const { run } = await json<{ run: AgentRunView }>(`/api/agent-runs/${id}`);
    if (['succeeded', 'failed', 'cancelled', 'unknown', 'timed_out'].includes(run.status)) return run;
    await new Promise(resolve => setTimeout(resolve, 200));
  }
  throw new Error(`运行未在限时内终止：${id}`);
}
async function configuredApplication(prompt: string, tools = false) {
  const app = await json<AgentApplicationDetail>('/api/agent-applications', 'POST', { name: `AT 生产路径 ${identity.slice(0, 8)}`, goal: '读取当前应用真实冻结目标并验证工具返回进入下一轮', kind: 'single', templateKey: 'single' }, { 'Idempotency-Key': randomUUID() });
  const definition = { ...app.draft.definition, members: app.draft.definition.members.map(member => ({ ...member, deploymentId, systemPrompt: prompt, toolIds: tools ? ['application_context'] : [] })) };
  return json<AgentApplicationDetail>(`/api/agent-applications/${app.application.id}/draft`, 'PATCH', { definition }, { 'If-Match': '1' });
}

async function stopRuntime() {
  if (runtime && runtime.exitCode === null) {
    const exited = new Promise<void>(resolve => runtime.once('exit', () => resolve()));
    runtime.kill('SIGTERM'); await exited;
  }
}
async function startRuntime() {
  const redisEnv=Object.fromEntries(Object.entries(env).filter(([key])=>key.startsWith('REDIS_')).map(([key,value])=>[key,String(value)]));
  runtime = spawn(resolve('apps/agent-runtime/.venv/bin/python'), ['-m', 'uvicorn', 'ai_studio_agent_runtime.app:app', '--host', '127.0.0.1', '--port', new URL(env.AGENT_RUNTIME_URL!).port, '--log-level', 'warning'], {
    cwd: resolve('apps/agent-runtime'), stdio: ['ignore', 'pipe', 'pipe'],
    env: { ...process.env, ...redisEnv, AGENT_RUNTIME_AUTH_KEY: env.AGENT_RUNTIME_AUTH_KEY!, AGENT_CONTROL_PLANE_URL: apiUrl, AGENT_MODEL_TEST_ORIGINS: 'http://127.0.0.1:4319', AGENT_RUNTIME_IMAGE_DIGEST: env.AGENT_RUNTIME_IMAGE_DIGEST! },
  });
  runtime.stdout?.resume(); runtime.stderr?.resume();
  const deadline = Date.now() + 15_000;
  while (true) {
    try { if ((await fetch(env.AGENT_RUNTIME_URL + '/health/ready')).ok) break; } catch { /* 等待进程启动 */ }
    if (Date.now() > deadline || runtime.exitCode !== null) throw new Error('Python正式执行服务未就绪');
    await new Promise(resolve => setTimeout(resolve, 100));
  }
}

beforeAll(async () => {
  env.AGENT_RUNTIME_URL = `http://127.0.0.1:${await vacantPort()}`;
  env.WEB_ORIGIN = `http://127.0.0.1:${await vacantPort()}`;headers.origin=env.WEB_ORIGIN;
  await db.insert(t.workspaces).values({ id: scope.workspaceId, name: 'AT 隔离测试空间' });
  await db.insert(t.users).values({ id: scope.userId, phone: `at-${identity.slice(0, 16)}`, passwordHash: 'not-a-login-password-hash' });
  await db.insert(t.memberships).values({ id: randomUUID(), ...scope, role: 'member' });
  await db.insert(t.sessions).values({ id: randomUUID(), ...scope, tokenHash: hmac(env.SESSION_TOKEN_PEPPER, cookieToken), lastSeenAt: new Date(), expiresAt: new Date(Date.now() + 3600_000) });
  await db.insert(t.providers).values({ id: providerId, workspaceId: scope.workspaceId, ownerUserId: scope.userId, name: 'AT 受控HTTP厂商', protocol: 'mock', baseUrl: 'http://127.0.0.1:4319/v1', origin: 'custom' });
  await db.insert(t.credentials).values({ id: credentialId, workspaceId: scope.workspaceId, ownerUserId: scope.userId, providerId, alias: 'AT临时测试凭据', ciphertext: encrypt(secret, env.CREDENTIAL_ENCRYPTION_KEY), mask: '••••' });
  // 模型目录未声明 tools 也不能阻止绑定；实际工具由 Agent 授权并经官方服务调用。
  const config = { name: 'AT 正式适配器测试', providerId, credentialId, model: 'controlled-member-a', capabilities: { operations: ['chat' as const], vision: false, cancel: true, parameters: ['system' as const, 'temperature' as const] }, parameters: { temperature: 0 }, endpointConfig: {} };
  await db.insert(t.deployments).values({ id: deploymentId, workspaceId: scope.workspaceId, ownerUserId: scope.userId, name: config.name, providerId, credentialId, config });
  await db.insert(t.deploymentVersions).values({ id: randomUUID(), workspaceId: scope.workspaceId, deploymentId, version: 1, config });
  model = await startAgentModelServer();
  api = (await createApp(env)).app; apiUrl = await api.listen({ port: 0, host: '127.0.0.1' });
  await startRuntime();
  worker = new AgentEngine(db, env); await worker.start();
}, 120_000);

afterAll(async () => {
  await worker?.close();
  await stopRuntime();
  await api?.close(); await model?.close();
  const queue = new Queue('agent-runs', { connection: redisOptions(env), prefix: env.REDIS_KEY_PREFIX });
  // 命名空间本轮随机生成，只有本测试创建的Agent队列。
  await queue.obliterate({ force: false }); await queue.close();
  try {
    const assets=new AssetStore(db,env);for(const id of iconAssets)await assets.delete({accountId:scope.userId,workspaceId:scope.workspaceId},id);
    await db.delete(t.artifacts).where(and(eq(t.artifacts.workspaceId,scope.workspaceId),eq(t.artifacts.accountId,scope.userId)));
    for (const table of [t.agentApiKeys, t.agentEvents, t.agentOperationLedger, t.agentOutbox, t.agentRuntimeExecutions, t.agentRuns, t.agentExecutionIdentities, t.agentModelBindings, t.agentMemberVersions, t.agentApplicationVersions, t.agentSessions, t.agentApplicationCreationKeys, t.agentApplicationDrafts, t.agentApplications, t.agentResourceVersions, t.agentResources]) {
      await db.delete(table).where(and(eq(table.workspaceId, scope.workspaceId), eq(table.ownerUserId, scope.userId)));
    }
    for (const table of [t.auditEvents, t.businessSessions, t.userModelParameterDefaults, t.deploymentVersions, t.deployments, t.credentials, t.providers, t.sessions, t.memberships]) await db.delete(table).where(eq(table.workspaceId, scope.workspaceId));
    await db.delete(t.users).where(eq(t.users.id, scope.userId));
    await db.delete(t.workspaces).where(eq(t.workspaces.id, scope.workspaceId));
    await mkdir('output/agent-core', { recursive: true });
    await writeFile('output/agent-core/production-path.json', JSON.stringify({ mode: '受控HTTP模型；真实MySQL/Redis/Python AgentScope正式路径；非Live/非Docker', runs: proof, requestCount: model?.requests.length ?? 0 }, null, 2));
  } finally { await pool.end(); }
}, 120_000);

describe('AgentScope 正式服务纵向路径', () => {
  it('底座更新后发布入口自动适配，明确拒绝后原会话可继续发送，不重放旧Run',async()=>{
    const app=await configuredApplication('runtime-upgrade-regression');
    const publication=await json<{deployment:{id:string;revision:number}}>(`/api/agent-applications/${app.application.id}/publish`,'POST',{expectedRevision:app.draft.revision,expectedDeploymentRevision:0},{'Idempotency-Key':randomUUID()});
    const path=`/api/agent-deployments/${publication.deployment.id}/runs`,oldKey=randomUUID(),input={input:'before-runtime-upgrade'};
    const first=await json<{run:AgentRunView}>(path,'POST',input,{'Idempotency-Key':oldKey});
    expect((await waitTerminal(first.run.id)).status).toBe('succeeded');
    const oldDigest=env.AGENT_RUNTIME_IMAGE_DIGEST!;
    try{
      await stopRuntime();env.AGENT_RUNTIME_IMAGE_DIGEST=`sha256:${'d'.repeat(64)}`;await startRuntime();
      const before=model.requests.length;
      expect((await json<{run:AgentRunView}>(path,'POST',input,{'Idempotency-Key':oldKey})).run.id).toBe(first.run.id);
      expect(model.requests).toHaveLength(before);
      const next=await json<{run:AgentRunView}>(path,'POST',{input:'after-runtime-upgrade',sessionId:first.run.sessionId},{'Idempotency-Key':randomUUID()});
      expect((await waitTerminal(next.run.id)).status).toBe('succeeded');
      expect(next.run.applicationVersionId).toBe(first.run.applicationVersionId);
      const current=await json<{deployment:{publishedVersion:number;revision:number}}>(`/api/agent-applications/${app.application.id}/releases`);
      expect(current.deployment).toMatchObject({publishedVersion:1,revision:publication.deployment.revision+1});
      const [old]=await db.select().from(t.agentRuns).where(eq(t.agentRuns.id,first.run.id));
      const [fresh]=await db.select().from(t.agentRuns).where(eq(t.agentRuns.id,next.run.id));
      expect(old.expectedRuntimeDigest).toBe(oldDigest);expect(fresh.expectedRuntimeDigest).toBe(env.AGENT_RUNTIME_IMAGE_DIGEST);
      // Deliberately submit a stale fixed debug request to the actual runtime.
      const count=model.requests.length;
      env.AGENT_RUNTIME_IMAGE_DIGEST=oldDigest;
      const refused=await json<{run:AgentRunView}>('/api/agent-runs','POST',{applicationVersionId:first.run.applicationVersionId,input:'must-not-reach-model'},{'Idempotency-Key':randomUUID()});
      expect(await waitTerminal(refused.run.id)).toMatchObject({status:'failed',errorCode:'RUNTIME_IMAGE_MISMATCH'});
      expect(model.requests).toHaveLength(count);
      env.AGENT_RUNTIME_IMAGE_DIGEST=`sha256:${'d'.repeat(64)}`;
      const continued=await json<{run:AgentRunView}>('/api/agent-runs','POST',{applicationVersionId:first.run.applicationVersionId,input:'continue-after-failed',sessionId:refused.run.sessionId},{'Idempotency-Key':randomUUID()});
      expect((await waitTerminal(continued.run.id)).status).toBe('succeeded');
      expect(continued.run.id).not.toBe(refused.run.id);expect(continued.run.sessionId).toBe(refused.run.sessionId);
      for(const run of [first.run,next.run,refused.run,continued.run])proof.push({runId:run.id,status:(await waitTerminal(run.id)).status,events:[]});
    }finally{await stopRuntime();env.AGENT_RUNTIME_IMAGE_DIGEST=oldDigest;await startRuntime();}
  },120000);
  it('正式版本仅成功发布递增，调试和失败不占号，回退保留待发布配置', async () => {
    let app = await configuredApplication('publication-workflow-one');
    const path = `/api/agent-applications/${app.application.id}`;
    const compile = () => json(`${path}/compile`, 'POST', { expectedRevision: app.draft.revision });
    const edit = async (prompt: string) => { app = await json<AgentApplicationDetail>(`${path}/draft`, 'PATCH', { definition: { ...app.draft.definition, members: app.draft.definition.members.map(member => ({ ...member, systemPrompt: prompt })) } }, { 'If-Match': String(app.draft.revision) }); };
    type Publication = { release: { id: string; version: number }; deployment: { id: string; revision: number; publishedVersion: number } };
    const publish = (pointer = 0, key = randomUUID()) => json<Publication>(`${path}/publish`, 'POST', { expectedRevision: app.draft.revision, expectedDeploymentRevision: pointer }, { 'Idempotency-Key': key });
    await compile(); await edit('publication-workflow-two'); await compile();
    expect((await json<{ items: unknown[] }>(`${path}/versions`)).items).toEqual([]);
    expect((await json<AgentApplicationDetail>(path)).application.status).toBe('pending_publish');
    const requestsBefore = model.requests.length;
    const first = await publish(); expect(first.release.version).toBe(1);
    expect((await json<AgentApplicationDetail>(path)).application).toMatchObject({ status: 'published', publishedVersion: 1, latestVersion: 1 });
    await edit('publication-workflow-three');
    expect(app.application).toMatchObject({ status: 'pending_publish', publishedVersion: 1 });
    const runtimeUrl = env.AGENT_RUNTIME_URL, retryKey = randomUUID();
    try { env.AGENT_RUNTIME_URL = `http://127.0.0.1:${await vacantPort()}`; await expect(publish(first.deployment.revision, retryKey)).rejects.toThrow(/RUNTIME_LOAD_FAILED/); } finally { env.AGENT_RUNTIME_URL = runtimeUrl; }
    expect((await json<{ items: { version: number }[] }>(`${path}/versions`)).items.map(item => item.version)).toEqual([1]);
    const second = await publish(first.deployment.revision, retryKey); expect(second.release.version).toBe(2);
    const replay = await publish(first.deployment.revision, retryKey); expect(replay.deployment.revision).toBe(second.deployment.revision);
    await edit('pending-change-retained-after-rollback');
    const rollback = await json<{ publishedVersion: number; revision: number }>(`/api/agent-deployments/${second.deployment.id}/rollback`, 'POST', { releaseId: first.release.id, expectedRevision: second.deployment.revision }, { 'Idempotency-Key': randomUUID() });
    expect(rollback.publishedVersion).toBe(1);
    const current = await json<AgentApplicationDetail>(path);
    expect(current.application).toMatchObject({ status: 'pending_publish', publishedVersion: 1, latestVersion: 2 });
    expect(current.draft.definition.members[0].systemPrompt).toBe('pending-change-retained-after-rollback');
    expect((await json<{ items: { version: number }[] }>(`${path}/versions`)).items.map(item => item.version)).toEqual([2, 1]);
    const third = await publish(rollback.revision); expect(third.release.version).toBe(3);
    expect(model.requests.length).toBe(requestsBefore);
  }, 120_000);

  it('官方服务多团队并发、下一轮热发布、幂等、通知丢失、加载失败与回滚',async()=>{
    type Publication={release:{id:string;applicationVersionId:string};deployment:{id:string;revision:number}};
    const publish=(app:AgentApplicationDetail,pointer=0)=>json<Publication>(`/api/agent-applications/${app.application.id}/publish`,'POST',{expectedRevision:app.draft.revision,expectedDeploymentRevision:pointer},{'Idempotency-Key':randomUUID()});
    const apps:AgentApplicationDetail[]=[];
    for(const [index,templateKey] of (['sequential','parallel','single'] as const).entries()){
      let app=await configuredApplication(`isolated-team-${index}`);
      if(templateKey!=='single'){
        const leader=app.draft.definition.members[0];
        const members=[leader,{...leader,key:'member_b',name:'成员B',systemPrompt:`isolated-team-${index}-B`}];
        if(templateKey==='parallel')members.push({...leader,key:'aggregator',name:'汇总成员',systemPrompt:`isolated-team-${index}-汇总`});
        app=await json<AgentApplicationDetail>(`/api/agent-applications/${app.application.id}/draft`,'PATCH',{applicationName:`团队${index}`,definition:{...app.draft.definition,kind:'multi',templateKey,members}},{'If-Match':String(app.draft.revision)});
      }
      apps.push(app);
    }
    const publications=await Promise.all(apps.map(app=>publish(app)));
    const start=model.requests.length;
    const releaseGate=model.hold(body=>JSON.stringify(body.messages).includes('concurrent-round'));
    let created!:{run:AgentRunView}[],updated!:AgentApplicationDetail,newPublication!:Publication;
    const keys=apps.map(()=>randomUUID());
    try{
      created=await Promise.all(publications.map((pub,index)=>json<{run:AgentRunView}>(`/api/agent-deployments/${pub.deployment.id}/runs`,'POST',{input:`concurrent-round-${index}`},{'Idempotency-Key':keys[index]})));
      const deadline=Date.now()+30000;
      while(model.requests.length-start<4&&Date.now()<deadline)await new Promise(resolve=>setTimeout(resolve,150));
      expect(model.requests.length-start).toBe(4); // two parallel workers + sequential leader + single
      expect(new Set(created.map(item=>item.run.sessionId)).size).toBe(3);
      const current=apps[2];
      updated=await json<AgentApplicationDetail>(`/api/agent-applications/${current.application.id}/draft`,'PATCH',{definition:{...current.draft.definition,members:current.draft.definition.members.map(member=>({...member,systemPrompt:'isolated-team-2-hot',icon:{kind:'builtin',name:'headset'}}))}},{'If-Match':String(current.draft.revision)});
      newPublication=await publish(updated,publications[2].deployment.revision);
      expect(newPublication.release.applicationVersionId).not.toBe(created[2].run.applicationVersionId);
      const active=await json<{run:AgentRunView}>(`/api/agent-runs/${created[2].run.id}`);
      expect(active.run.status).toBe('running');
      expect(active.run.applicationVersionId).toBe(publications[2].release.applicationVersionId);
    }finally{releaseGate();}
    const completed=await Promise.all(created.map(item=>waitTerminal(item.run.id)));
    // Capture every terminal outcome before asserting, including failed teams.
    const completedEvents=await Promise.all(completed.map(async run=>{
      const events=await json<{items:AgentEvent[]}>(`/api/agent-runs/${run.id}/events?after=0`);
      proof.push({runId:run.id,status:run.status,events:events.items.map(event=>event.eventType)});
      return events;
    }));
    for(const [index,run]of completed.entries()){
      const events=completedEvents[index];
      expect(run.status,JSON.stringify({code:run.errorCode,events:events.items.filter(event=>/failed|error|unknown/.test(event.eventType)).map(event=>({type:event.eventType,payload:event.payload}))})).toBe('succeeded');
      expect(run.result?.text).toContain(`isolated-team-${index}`);
      for(const other of [0,1,2].filter(value=>value!==index))expect(run.result?.text).not.toContain(`isolated-team-${other}`);
      expect(events.items.some(event=>event.payload.serviceEntry==='agentscope.app.ChatService.run')).toBe(true);
    }
    const callCount=model.requests.length;
    const replay=await json<{run:AgentRunView}>(`/api/agent-deployments/${publications[2].deployment.id}/runs`,'POST',{input:'concurrent-round-2'},{'Idempotency-Key':keys[2]});
    expect(replay.run.id).toBe(created[2].run.id);expect(model.requests).toHaveLength(callCount);
    // Discard advisory notifications: the durable DB pointer must still win.
    await db.update(t.agentOutbox).set({deliveredAt:new Date()}).where(and(eq(t.agentOutbox.workspaceId,scope.workspaceId),eq(t.agentOutbox.kind,'configuration.published')));
    const next=await json<{run:AgentRunView}>(`/api/agent-deployments/${newPublication.deployment.id}/runs`,'POST',{input:'next-round',sessionId:created[2].run.sessionId},{'Idempotency-Key':randomUUID()});
    expect(next.run.applicationVersionId).toBe(newPublication.release.applicationVersionId);
    const nextDone=await waitTerminal(next.run.id);expect(nextDone.status).toBe('succeeded');
    expect(nextDone.presentation?.icon).toEqual({kind:'builtin',name:'headset'});
    const nextEvents=await json<{items:AgentEvent[]}>(`/api/agent-runs/${next.run.id}/events?after=0`);
    expect(nextEvents.items.some(e=>e.eventType==='context.checkpoint.restored')).toBe(true);
    expect(JSON.stringify(model.requests.at(-1)?.messages)).toContain('isolated-team-2-hot');
    const countBeforeFailure=model.requests.length;
    await stopRuntime();
    try{
      const failed=await fetch(apiUrl+`/api/agent-applications/${updated.application.id}/publish`,{method:'POST',headers:{...headers,'Idempotency-Key':randomUUID()},body:JSON.stringify({expectedRevision:updated.draft.revision,expectedDeploymentRevision:newPublication.deployment.revision})});
      expect(failed.status).toBe(503);
      const current=await json<{deployment:{releaseId:string}}>(`/api/agent-applications/${updated.application.id}/releases`);
      expect(current.deployment.releaseId).toBe(newPublication.release.id);
      expect(model.requests).toHaveLength(countBeforeFailure);
    }finally{await startRuntime();}
    const rollback=await json<{revision:number}>(`/api/agent-deployments/${newPublication.deployment.id}/rollback`,'POST',{releaseId:publications[2].release.id,expectedRevision:newPublication.deployment.revision},{'Idempotency-Key':randomUUID()});
    expect(rollback.revision).toBe(newPublication.deployment.revision+1);
    const rolled=await json<{run:AgentRunView}>(`/api/agent-deployments/${newPublication.deployment.id}/runs`,'POST',{input:'rollback-round',sessionId:created[2].run.sessionId},{'Idempotency-Key':randomUUID()});
    expect(rolled.run.applicationVersionId).toBe(publications[2].release.applicationVersionId);
    expect((await waitTerminal(rolled.run.id)).status).toBe('succeeded');
    proof.push({runId:next.run.id,status:'succeeded',events:nextEvents.items.map(event=>event.eventType)},{runId:rolled.run.id,status:'succeeded',events:['hot-rollback-next-turn']});
  },300000);
  it('图标实际上传 MinIO、鉴权读取、草稿保存及非法资产引用拒绝',async()=>{
    const bytes=await sharp({create:{width:16,height:16,channels:3,background:'#556677'}}).png().toBuffer();
    const form=new FormData();form.append('file',new Blob([bytes],{type:'image/png'}),'icon.png');
    const upload=await fetch(apiUrl+'/api/agent-icons',{method:'POST',headers:{origin:env.WEB_ORIGIN,'x-studio-request':'1',cookie:headers.cookie},body:form});
    expect(upload.status).toBe(200);
    const icon=await upload.json() as {kind:'upload';assetId:string};iconAssets.push(icon.assetId);
    const image=await fetch(apiUrl+`/api/agent-icons/${icon.assetId}`,{headers});
    expect(image.status).toBe(200);expect(image.headers.get('content-type')).toContain('image/webp');expect((await image.arrayBuffer()).byteLength).toBeGreaterThan(0);
    expect((await fetch(apiUrl+`/api/agent-icons/${icon.assetId}`)).status).toBe(401);
    const application=await configuredApplication('图标测试');
    const definition={...application.draft.definition,members:application.draft.definition.members.map(member=>({...member,icon}))};
    const saved=await json<AgentApplicationDetail>(`/api/agent-applications/${application.application.id}/draft`,'PATCH',{definition},{'If-Match':'2'});
    expect(saved.draft.definition.members[0].icon).toEqual(icon);
    const invalid={...definition,members:definition.members.map(member=>({...member,icon:{kind:'upload',assetId:randomUUID()}}))};
    const rejected=await fetch(apiUrl+`/api/agent-applications/${application.application.id}/draft`,{method:'PATCH',headers:{...headers,'If-Match':'3'},body:JSON.stringify({definition:invalid})});expect(rejected.status).toBe(404);
  });
  it('一键发布真实构造但不调用模型；API Key 流式运行、重连幂等、作用域及撤销',async()=>{
    const application=await configuredApplication('外部流式验收：只读回答');
    const before=model.requests.length,publicationKey=randomUUID(),publishBody={expectedRevision:2,expectedDeploymentRevision:0};
    const path=`/api/agent-applications/${application.application.id}/publish`;
    const published=await json<{release:{id:string;validationRunId:null;loadEvidence:{modelCallPerformed:false}};deployment:{id:string;revision:number};streamPath:string}>(path,'POST',publishBody,{'Idempotency-Key':publicationKey});
    expect(published.release.validationRunId).toBeNull();
    expect(published.release.loadEvidence.modelCallPerformed).toBe(false);
    expect(model.requests).toHaveLength(before);
    const replay=await json<typeof published>(path,'POST',publishBody,{'Idempotency-Key':publicationKey});
    expect(replay.deployment).toEqual(published.deployment);
    const key=await json<{id:string;secret:string;mask:string}>('/api/agent-api-keys','POST',{name:'本轮外部调用',applicationIds:[application.application.id],expiresInDays:7});
    expect(JSON.stringify(await json('/api/agent-api-keys'))).not.toContain(key.secret);
    const [stored]=await db.select().from(t.agentApiKeys).where(eq(t.agentApiKeys.id,key.id));
    expect(stored.secretHash).not.toBe(key.secret);expect(stored.secretHash).toHaveLength(64);
    const callKey=randomUUID(),body={input:'外部调用测试'},callHeaders={'Content-Type':'application/json',Authorization:`Bearer ${key.secret}`,'Idempotency-Key':callKey};
    const call=(endpoint=published.streamPath,value:unknown=body,auth=callHeaders)=>fetch(apiUrl+endpoint,{method:'POST',headers:auth,body:JSON.stringify(value)});
    const unauthorized=await call(published.streamPath,body,{'Content-Type':'application/json',Authorization:'','Idempotency-Key':callKey});expect(unauthorized.status).toBe(401);
    expect((await call(published.streamPath.replace(scope.workspaceId,randomUUID()))).status).toBe(401);
    expect((await call(published.streamPath.replace(application.application.id,randomUUID()))).status).toBe(403);
    expect((await call(published.streamPath+'?api_key=forbidden')).status).toBe(400);
    const response=await call();expect(response.status).toBe(200);expect(response.headers.get('content-type')).toContain('text/event-stream');
    const stream=await response.text();expect(stream).toContain('event: message.delta');expect(stream).toContain('event: run.completed');expect(stream).not.toContain(secret);expect(stream).not.toContain('model.request');
    const started=JSON.parse(stream.split('\n').find(line=>line.startsWith('data: '))!.slice(6)) as {runId:string;sessionId:string};
    const [run]=await db.select().from(t.agentRuns).where(eq(t.agentRuns.id,started.runId));expect(run.callerTokenId).toBe(key.id);expect(run.status).toBe('succeeded');
    const calls=model.requests.length;
    expect(await (await call()).text()).toContain('event: run.completed');expect(model.requests).toHaveLength(calls);
    const secondKey=await json<typeof key>('/api/agent-api-keys','POST',{name:'同账户另一密钥',applicationIds:[application.application.id],expiresInDays:7});
    const wrongSession=await call(published.streamPath,{input:'不能接管',sessionId:started.sessionId},{...callHeaders,Authorization:`Bearer ${secondKey.secret}`,'Idempotency-Key':randomUUID()});expect(wrongSession.status).toBe(404);
    await json(`/api/agent-api-keys/${key.id}`,'DELETE',{});
    expect((await call()).status).toBe(401);
    const repository=new AgentApiKeyRepository(db,env);
    await expect(repository.revoke({...scope,userId:randomUUID()},secondKey.id)).rejects.toMatchObject({statusCode:404});
    await db.update(t.agentApiKeys).set({expiresAt:new Date(Date.now()-1000)}).where(eq(t.agentApiKeys.id,secondKey.id));
    await expect(repository.authorize(`Bearer ${secondKey.secret}`,scope.workspaceId,application.application.id)).rejects.toMatchObject({statusCode:401});
    proof.push({runId:run.id,status:run.status,events:['runtime-configuration-loaded','external.message.delta','external.run.completed']});
  },180000);

  it('AT-01/02：页面同款API创建Run，经真实队列/HTTP调用AgentScope并完成工具往返', async () => {
    const offset=model.requests.length;
    const app = await configuredApplication('参数测试-正式路径-A', true);
    const version = await json<{ versionId: string }>(`/api/agent-applications/${app.application.id}/compile`, 'POST', { expectedRevision: app.draft.revision });
    const created = await json<{ run: AgentRunView }>('/api/agent-runs', 'POST', { applicationVersionId: version.versionId, input: '先读取应用目标，再总结。' }, { 'Idempotency-Key': randomUUID() });
    const run = await waitTerminal(created.run.id);
    const events = await json<{ items: AgentEvent[] }>(`/api/agent-runs/${run.id}/events?after=0`);
    proof.push({ runId: run.id, status: run.status, events: events.items.map(event => event.eventType) });
    expect(run.status, run.safeMessage ?? '').toBe('succeeded');
    expect(model.requests.length-offset).toBe(2);
    expect(model.requests[offset].temperature).toBe(0);
    expect(model.requests[offset].messages.filter(message => message.role === 'system')).toHaveLength(1);
    expect(JSON.stringify(model.requests[offset].messages)).toContain('参数测试-正式路径-A');
    expect(model.requests[offset+1].messages.some(message => message.role === 'tool' && JSON.stringify(message.content).includes('冻结目标'))).toBe(true);
    expect(events.items.map(event => event.eventType)).toContain('context.snapshot.created');
    expect(events.items.map(event => event.eventType)).toContain('tool.operation.succeeded');
    expect(events.items.some(event=>event.eventType==='tool.operation.result.delta'&&JSON.stringify(event.payload).includes('冻结目标'))).toBe(true);
    const toolEnd=events.items.find(event=>event.eventType==='tool.operation.succeeded')!;
    expect(events.items.find(event=>event.eventType==='tool.operation.started'&&event.spanId===toolEnd.spanId)?.parentSpanId).toBe(toolEnd.parentSpanId);
    expect(events.items.some(event=>event.payload.serviceEntry==='agentscope.app.ChatService.run'&&event.payload.frameworkVersion==='2.0.8'&&event.instanceId&&event.payload.executionId)).toBe(true);
    expect(events.items.map(event => event.eventSequence)).toEqual(events.items.map((_, index) => String(index + 1)));
    expect(JSON.stringify(events)).not.toContain(secret);
    expect(JSON.stringify(run)).not.toContain(secret);
  }, 120_000);

  it('AT-05/06：真实Skill加载、MCP传输、成员记忆注入及CAS写入在新运行可读取', async () => {
    const app = await configuredApplication('必须依据记忆和获准工具作答。');
    const resource = (body: unknown) => json<{ id: string; versionId: string }>('/api/agent-resources', 'POST', body);
    const skill = await resource({ type: 'skill', name: 'AT 指令资源', manifest: { name: 'at_skill', description: '核对运行上下文', instructions: '遵循已授权数据，禁止访问其他账户。', executionMode: 'instruction_only', scriptsDeclared: false } });
    const mcp = await resource({ type: 'mcp', name: 'AT 只读MCP', manifest: { url: 'http://127.0.0.1:4319/mcp', transport: 'streamable-http', readOnly: true, allowedTools: ['inspect_context'] } });
    const memory = await resource({ type: 'memory', name: 'AT 成员记忆', manifest: { applicationId: app.application.id, memberKey: app.draft.definition.members[0].key, text: '持久记忆种子-AT06' } });
    const changed = await json<AgentApplicationDetail>(`/api/agent-applications/${app.application.id}/draft`, 'PATCH', { definition: { ...app.draft.definition, members: app.draft.definition.members.map(member => ({ ...member, skillVersionIds: [skill.versionId], mcpConnectionIds: [mcp.versionId], memoryResourceIds: [memory.id], memoryWrite: 'append_reply' })) } }, { 'If-Match': String(app.draft.revision) });
    const version = await json<{ versionId: string }>(`/api/agent-applications/${app.application.id}/compile`, 'POST', { expectedRevision: changed.draft.revision });
    const first = model.requests.length;
    const created = await json<{ run: AgentRunView }>('/api/agent-runs', 'POST', { applicationVersionId: version.versionId, input: '请先调用只读MCP工具，再结合记忆总结。' }, { 'Idempotency-Key': randomUUID() });
    const run = await waitTerminal(created.run.id);
    const events = await json<{ items: AgentEvent[] }>(`/api/agent-runs/${run.id}/events?after=0`);
    proof.push({ runId: run.id, status: run.status, events: events.items.map(event => event.eventType) });
    expect(run.status, `${run.errorCode}: ${run.safeMessage}`).toBe('succeeded');
    expect(model.mcpCalls.length).toBe(1);
    expect(JSON.stringify(model.requests.slice(first))).toContain('真实本地MCP传输返回-AT05');
    expect(JSON.stringify(model.requests[first].messages)).toContain('持久记忆种子-AT06');
    for (const type of ['skill.loaded', 'memory.queried', 'memory.injected', 'memory.written', 'tool.operation.succeeded']) expect(events.items.map(event => event.eventType)).toContain(type);
    const listed = await json<{ items: { id: string; currentRevision: number }[] }>('/api/agent-resources');
    expect(listed.items.find(item => item.id === memory.id)?.currentRevision).toBe(2);
    // 真实终止Python进程并重启，同会话从持久检查点及记忆恢复。
    await stopRuntime(); await startRuntime();
    const next = await json<{ run: AgentRunView }>('/api/agent-runs', 'POST', { applicationVersionId: version.versionId, sessionId: run.sessionId, input: '读取上次保存的结果。' }, { 'Idempotency-Key': randomUUID() });
    expect((await waitTerminal(next.run.id)).status).toBe('succeeded');
    expect(JSON.stringify(model.requests.at(-1)?.messages)).toContain('真实本地MCP传输返回-AT05');
    const restored = await json<{ items: AgentEvent[] }>(`/api/agent-runs/${next.run.id}/events?after=0`);
    expect(restored.items.some(event => event.eventType === 'context.checkpoint.restored')).toBe(true);
  }, 180_000);

  it('AT-03/R4：React修改提示词影响新请求，旧快照不变，网页手机共享Run', async () => {
    const app = await configuredApplication('浏览器参数测试-旧');
    const vite = await createViteServer({ configFile: resolve('apps/web/vite.config.ts'), server: { port: Number(new URL(env.WEB_ORIGIN).port), strictPort: true, proxy: { '/api': { target: apiUrl } } } });
    const browser = await chromium.launch({ channel: 'chrome', headless: true });
    try {
      await vite.listen();
      const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
      await context.addCookies([{ name: 'studio_session', value: cookieToken, url: env.WEB_ORIGIN }]);
      const page = await context.newPage();
      const errors: string[] = []; page.on('pageerror', error => errors.push(error.message));
      await page.goto(`${env.WEB_ORIGIN}/#agent?view=conversation&application=${app.application.id}`);
      await page.getByRole('textbox', { name: '给 Agent 发送消息' }).fill('浏览器正式提交测试');
      const submitted = page.waitForResponse(response => response.url().endsWith('/api/agent-runs') && response.request().method() === 'POST');
      await page.getByRole('button', { name: '发送消息', exact: true }).click();
      const response = await submitted;
      expect(response.status()).toBe(202);
      const created = await response.json() as { run: AgentRunView };
      expect((await waitTerminal(created.run.id)).status).toBe('succeeded');
      await page.getByText('浏览器参数测试-旧', { exact: false }).last().waitFor();
      await page.locator('.as-conversation [data-terminal="true"]').first().waitFor();
      const runId = await page.locator('.as-conversation').getAttribute('data-run-id');
      expect(runId).toBe(created.run.id);
      await mkdir('output/playwright/agent-core', { recursive: true });
      await page.screenshot({ path: 'output/playwright/agent-core/conversation.png' });
      await page.getByRole('button', { name: '手机预览', exact: true }).click();
      expect(await page.locator('.as-conversation').getAttribute('data-run-id')).toBe(runId);
      await page.screenshot({ path: 'output/playwright/agent-core/mobile-preview.png' });
      const before = await json<{ items: AgentEvent[] }>(`/api/agent-runs/${created.run.id}/events?after=0`);
      await page.goto(`${env.WEB_ORIGIN}/#agent?view=member&application=${app.application.id}`);
      await page.getByRole('textbox', { name: '系统提示词', exact: true }).fill('浏览器参数测试-新');
      const saved = page.waitForResponse(response => response.url().endsWith('/draft') && response.request().method() === 'PATCH');
      await page.getByRole('button', { name: '保存并继续', exact: true }).first().click();
      expect((await saved).ok()).toBe(true);
      await browserExpect(page).toHaveURL(/#\/agents\/releases/);
      await page.getByRole('button',{name:'调试',exact:true}).click();
      await page.getByRole('textbox', { name: '给 Agent 发送消息' }).fill('验证新冻结定义');
      await browserExpect(page.getByRole('button', { name: '发送消息', exact: true })).toBeEnabled({ timeout: 10000 }).catch(async error => {
        await page.screenshot({ path: 'output/playwright/agent-core/disabled-submit.png' });
        await writeFile('output/agent-core/browser-failure.txt', await page.locator('body').innerText());
        throw error;
      });
      const [resubmitted] = await Promise.all([
        page.waitForResponse(response => response.url().endsWith('/api/agent-runs') && response.request().method() === 'POST'),
        page.getByRole('button', { name: '发送消息', exact: true }).click(),
      ]);
      const next = await resubmitted.json() as { run: AgentRunView };
      expect((await waitTerminal(next.run.id)).status).toBe('succeeded');
      expect(JSON.stringify(model.requests.at(-1)?.messages)).toContain('浏览器参数测试-新');
      expect(next.run.applicationVersionId).not.toBe(created.run.applicationVersionId);
      const after = await json<{ items: AgentEvent[] }>(`/api/agent-runs/${created.run.id}/events?after=0`);
      expect(after).toEqual(before);
      await page.locator('.as-conversation [data-terminal="true"]').first().waitFor();
      await page.screenshot({ path: 'output/playwright/agent-core/updated-request.png' });
      await page.getByRole('button', { name: '运行记录', exact: true }).first().click();
      await page.getByRole('button', { name: '上下文检查', exact: true }).click();
      await page.locator('.as-code').filter({ hasText: '浏览器参数测试-新' }).waitFor();
      await page.screenshot({ path: 'output/playwright/agent-core/context.png' });
      // 固定发布API走同一真实执行链；这仍是源码模式，不算Docker部署通过。
      const release = (applicationVersionId: string) => json<{ id: string }>('/api/agent-releases', 'POST', { applicationVersionId }, { 'Idempotency-Key': randomUUID() });
      const oldRelease = await release(created.run.applicationVersionId), newRelease = await release(next.run.applicationVersionId);
      const firstPointer = await json<{ id: string; revision: number }>('/api/agent-deployments', 'POST', { releaseId: oldRelease.id, expectedRevision: 0 }, { 'Idempotency-Key': randomUUID() });
      const upgraded = await json<{ id: string; revision: number }>('/api/agent-deployments', 'POST', { releaseId: newRelease.id, expectedRevision: firstPointer.revision }, { 'Idempotency-Key': randomUUID() });
      await json(`/api/agent-deployments/${upgraded.id}/rollback`, 'POST', { releaseId: oldRelease.id, expectedRevision: upgraded.revision }, { 'Idempotency-Key': randomUUID() });
      const published = await json<{ run: AgentRunView }>(`/api/agent-deployments/${upgraded.id}/runs`, 'POST', { input: '固定发布回滚验收' }, { 'Idempotency-Key': randomUUID() });
      expect((await waitTerminal(published.run.id)).status).toBe('succeeded');
      expect(published.run.applicationVersionId).toBe(created.run.applicationVersionId);
      expect(JSON.stringify(model.requests.at(-1)?.messages)).toContain('浏览器参数测试-旧');
      const publishedEvents = await json<{ items: AgentEvent[] }>(`/api/agent-runs/${published.run.id}/events?after=0`);
      proof.push({ runId: published.run.id, status: 'succeeded', events: publishedEvents.items.map(event => event.eventType) });
      expect(errors).toEqual([]);
      await context.close();
    } finally { await browser.close(); await vite.close(); }
  }, 240_000);

  it('AT-04：顺序、并行汇总、主管协作使用独立模型并传递真实结果', async () => {
    const [deployment] = await db.select().from(t.deployments).where(eq(t.deployments.id, deploymentId));
    const secondId = randomUUID(), config = { ...deployment.config, model: 'controlled-member-b', parameters: { temperature: 0.7 } };
    await db.insert(t.deployments).values({ id: secondId, workspaceId: scope.workspaceId, ownerUserId: scope.userId, name: 'AT 成员B', providerId, credentialId, config });
    await db.insert(t.deploymentVersions).values({ id: randomUUID(), workspaceId: scope.workspaceId, deploymentId: secondId, version: 1, config });
    for (const templateKey of ['sequential', 'parallel', 'supervisor'] as const) {
      const app = await configuredApplication('成员A-提供证据');
      const member = app.draft.definition.members[0];
      const changed = await json<AgentApplicationDetail>(`/api/agent-applications/${app.application.id}/draft`, 'PATCH', { definition: { ...app.draft.definition, kind: 'multi', templateKey, members: [{...member,...(templateKey==='supervisor'?{allowTargets:['member_b']}:{})}, { ...member, key: 'member_b', name: '成员B', deploymentId: secondId, systemPrompt: '成员B-汇总证据' }] } }, { 'If-Match': String(app.draft.revision) });
      const version = await json<{ versionId: string }>(`/api/agent-applications/${app.application.id}/compile`, 'POST', { expectedRevision: changed.draft.revision });
      const start = model.requests.length;
      const created = await json<{ run: AgentRunView }>('/api/agent-runs', 'POST', { applicationVersionId: version.versionId, input: '传递证据并汇总' }, { 'Idempotency-Key': randomUUID() });
      const run = await waitTerminal(created.run.id);
      expect(run.status, run.safeMessage ?? '').toBe('succeeded');
      const requests = model.requests.slice(start);
      expect(requests.map(item => item.model)).toEqual(templateKey === 'supervisor' ? ['controlled-member-a', 'controlled-member-b', 'controlled-member-a'] : ['controlled-member-a', 'controlled-member-b']);
      expect(requests.find(item => item.model === 'controlled-member-b')?.temperature).toBe(0.7);
      expect(JSON.stringify(requests[1].messages)).toContain('成员A-提供证据');
      const events = await json<{ items: AgentEvent[] }>(`/api/agent-runs/${run.id}/events?after=0`);
      expect(events.items.some(event => event.eventType === 'agent.delegation.started' && (event.payload.parentMemberKeys as unknown[])?.length > 0)).toBe(true);
      proof.push({ runId: run.id, status: run.status, events: events.items.map(event => event.eventType) });
    }
  }, 240_000);

  it('AT-01：故意使factory拒绝冻结配置，正式Run必须失败且不调用厂商', async () => {
    const app = await configuredApplication('故障注入只作用本轮隔离数据');
    const compiled = await json<{ versionId: string }>(`/api/agent-applications/${app.application.id}/compile`, 'POST', { expectedRevision: app.draft.revision });
    const [version] = await db.select().from(t.agentApplicationVersions).where(eq(t.agentApplicationVersions.id, compiled.versionId));
    const definition = JSON.parse(version.definition);
    definition.members[0].model.parameters.unsupported_factory_probe = true;
    // 测试专用不可变新版本模拟损坏/越界编译产物，不修改真实用户或原冻结版本。
    const id = randomUUID();
    await db.insert(t.agentApplicationVersions).values({ ...version, id, version: version.version + 1, definition: JSON.stringify(definition), contentHash: agentApplicationHash(definition) });
    const count = model.requests.length;
    const created = await json<{ run: AgentRunView }>('/api/agent-runs', 'POST', { applicationVersionId: id, input: '不应发送到厂商' }, { 'Idempotency-Key': randomUUID() });
    const run = await waitTerminal(created.run.id);
    expect(run.status).toBe('failed');
    expect(run.errorCode).toBe('MODEL_PARAMETER_NOT_SUPPORTED');
    expect(model.requests).toHaveLength(count);
    const events = await json<{ items: AgentEvent[] }>(`/api/agent-runs/${run.id}/events?after=0`);
    expect(events.items.map(event => event.eventType)).not.toContain('run.completed');
    proof.push({ runId: run.id, status: run.status, events: events.items.map(event => event.eventType) });
  }, 60_000);
});
