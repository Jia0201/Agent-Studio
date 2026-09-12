import { randomUUID } from 'node:crypto';
import { beforeAll, afterAll, describe, expect, test } from 'vitest';
import { and, eq } from 'drizzle-orm';
import { createApp } from '../../apps/api/server';
import { initializeAdmin, type Actor } from '../../apps/api/auth';
import { loadEnvironment, seedCatalog, testPassword, testPhone } from '../../scripts/cli';
import { migrateDatabase, experiments } from '../../packages/database/index';
import type { RunView, Submit } from '../../packages/contracts/index';

describe('提示词模板真实 MySQL / API 闭环',()=>{
  const env=loadEnvironment(true);
  let system:Awaited<ReturnType<typeof createApp>>,cookieA='',cookieB='',cookieMember='',catalog:Awaited<ReturnType<typeof seedCatalog>>;
  let templateId='',version=1,runId='';
  const input={name:`模板集成 ${randomUUID()}`,description:'测试模板',content:'请用 {{language}} 回答',category:'测试分类',supportedOperations:['chat','system'],variables:[{name:'language',displayName:'语言',description:'语言',required:true,defaultValue:'中文'}],tags:['集成']};
  const request=(method:'GET'|'POST'|'PATCH'|'DELETE',url:string,payload?:unknown,cookie=cookieA)=>system.app.inject({method,url,payload:payload as Record<string,unknown>,headers:{cookie,origin:env.WEB_ORIGIN,'x-studio-request':'1'}});
  const login=async(phone:string,password:string)=>{const challenge=await request('GET','/api/auth/captcha',undefined,'');const browserCookie=challenge.cookies.map(item=>`${item.name}=${item.value}`).join('; ');const response=await request('POST','/api/auth/login/password',{phone,password,challengeId:challenge.json().challengeId,captcha:'T3ST'},browserCookie);expect(response.statusCode).toBe(200);return [browserCookie,...response.cookies.map(item=>`${item.name}=${item.value}`)].join('; ');};
  beforeAll(async()=>{await migrateDatabase(env);system=await createApp(env);const phone=testPhone(),password=testPassword(),phoneB=testPhone(),passwordB=testPassword();const account=await initializeAdmin(system.db,phone,password,`提示词 A ${randomUUID()}`);await initializeAdmin(system.db,phoneB,passwordB,`提示词 B ${randomUUID()}`);cookieA=await login(phone,password);cookieB=await login(phoneB,passwordB);const memberPhone=testPhone(),memberPassword=testPassword();expect((await request('POST','/api/admin/members',{phone:memberPhone,password:memberPassword,role:'member'})).statusCode).toBe(200);cookieMember=await login(memberPhone,memberPassword);catalog=await seedCatalog(system.db,env,account.workspaceId,'http://127.0.0.1:4319');});
  afterAll(async()=>{try{if(system&&runId)await request('POST',`/api/runs/${runId}/cancel`);}finally{await system?.app.close();}});
  test('新建、筛选、查看、版本冲突、同空间权限和跨空间 404',async()=>{
    const created=await request('POST','/api/prompt-templates',input);expect(created.statusCode).toBe(200);templateId=created.json().id;expect(created.json().currentVersion).toBe(1);
    const list=await request('GET','/api/prompt-templates?category='+encodeURIComponent(input.category)+'&operation=chat&search='+encodeURIComponent(input.name));expect(list.statusCode).toBe(200);expect(list.json().items.some((row:{id:string})=>row.id===templateId)).toBe(true);
    expect((await request('GET',`/api/prompt-templates/${templateId}`,undefined,cookieMember)).json().canEdit).toBe(false);
    expect((await request('PATCH',`/api/prompt-templates/${templateId}`,{expectedVersion:1,name:'非法编辑'},cookieMember)).statusCode).toBe(403);
    for(const path of [`/api/prompt-templates/${templateId}`,`/api/prompt-templates/${templateId}/versions`])expect((await request('GET',path,undefined,cookieB)).statusCode).toBe(404);
    expect((await request('PATCH',`/api/prompt-templates/${templateId}`,{expectedVersion:1,name:'跨空间'},cookieB)).statusCode).toBe(404);
    expect((await request('DELETE',`/api/prompt-templates/${templateId}`,undefined,cookieB)).statusCode).toBe(404);
    const updates=await Promise.all([request('PATCH',`/api/prompt-templates/${templateId}`,{expectedVersion:1,content:'第一版更新 {{language}}'}),request('PATCH',`/api/prompt-templates/${templateId}`,{expectedVersion:1,content:'并发更新 {{language}}'})]);expect(updates.map(row=>row.statusCode).sort()).toEqual([200,409]);version=2;
    expect((await request('GET',`/api/prompt-templates/${templateId}/versions`)).json().items.map((row:{version:number})=>row.version)).toEqual([2,1]);
  });
  test('变量与版本服务端验证、运行冻结、软删除不改历史',async()=>{
    const deployment=catalog.deployments.find(item=>item.config.capabilities.operations.includes('chat'))!;
    const submit={idempotencyKey:randomUUID(),mode:'conversation',operation:'chat',input:'用户在渲染后继续编辑的最终内容',attachments:[],promptTemplate:{templateId,templateVersion:version,variables:{language:'中文'}},variants:[{side:'A',deploymentId:deployment.id,parameters:{}}]};
    expect((await request('POST','/api/runs',{...submit,promptTemplate:{...submit.promptTemplate,templateVersion:999}})).statusCode).toBe(404);
    expect((await request('POST','/api/runs',{...submit,promptTemplate:{...submit.promptTemplate,variables:{language:''}}})).statusCode).toBe(400);
    const created=await request('POST','/api/runs',submit);expect(created.statusCode).toBe(200);const run=created.json<RunView[]>()[0];runId=run.id;expect(run.snapshot.renderedPrompt).toBe(submit.input);expect(run.snapshot.promptTemplateVersion).toBe(2);expect(run.snapshot.promptTemplateVariables).toEqual({language:'中文'});
    expect((await request('GET',`/api/prompt-templates/${templateId}`)).json().usageCount).toBe(1);
    expect((await request('POST',`/api/runs/${runId}/cancel`)).statusCode).toBe(200);
    expect((await request('PATCH',`/api/prompt-templates/${templateId}`,{expectedVersion:2,content:'改变后的模板 {{language}}'})).statusCode).toBe(200);
    expect((await request('DELETE',`/api/prompt-templates/${templateId}`)).statusCode).toBe(200);
    expect((await request('GET',`/api/prompt-templates/${templateId}`)).statusCode).toBe(404);
    expect((await request('GET',`/api/prompt-templates/${templateId}/versions`)).json().items).toHaveLength(3);
    const history=(await request('GET',`/api/runs/${runId}`)).json<RunView>();expect(history.snapshot).toEqual(run.snapshot);
    const list=(await request('GET','/api/prompt-templates?search='+encodeURIComponent(input.name))).json();expect(list.items).toHaveLength(0);
  });
  test('同一模型配置的 A/B 系统模板在运行、实验及复制参数后分别冻结',async()=>{
    const createdA=await request('POST','/api/prompt-templates',{...input,name:'分支 A '+randomUUID(),content:'系统 A {{language}}',supportedOperations:['system']});
    const createdB=await request('POST','/api/prompt-templates',{...input,name:'分支 B '+randomUUID(),content:'系统 B {{language}}',supportedOperations:['system']});
    expect(createdA.statusCode).toBe(200);expect(createdB.statusCode).toBe(200);
    const ids=[createdA.json().id,createdB.json().id] as string[],deployment=catalog.deployments.find(item=>item.config.capabilities.operations.includes('chat'))!;
    const payload:Submit={idempotencyKey:randomUUID(),mode:'experiment',operation:'chat',input:'两个分支共享的用户输入',attachments:[],variants:[{side:'A',deploymentId:deployment.id,parameters:{system:'系统 A 中文，用户修改后'},systemPromptTemplate:{templateId:ids[0],templateVersion:1,variables:{language:'中文'}}},{side:'B',deploymentId:deployment.id,parameters:{system:'系统 B 英文，用户修改后'},systemPromptTemplate:{templateId:ids[1],templateVersion:1,variables:{language:'英文'}}}]};
    const started:string[]=[];
    try{
      const response=await request('POST','/api/runs',payload);expect(response.statusCode).toBe(200);const rows=response.json<RunView[]>();started.push(...rows.map(row=>row.id));expect(rows).toHaveLength(2);
      for(const [index,side] of (['A','B'] as const).entries()){const row=rows.find(item=>item.side===side)!;expect(row.snapshot.systemPromptTemplate).toEqual({promptTemplateId:ids[index],promptTemplateVersion:1,promptTemplateVariables:payload.variants[index].systemPromptTemplate!.variables,renderedPrompt:payload.variants[index].parameters.system});}
      const saved=await request('POST','/api/experiments',{name:'分支模板冻结 '+randomUUID(),snapshot:payload});expect(saved.statusCode).toBe(200);
      const actor=(await request('GET','/api/auth/me')).json<Actor>();
      const [experiment]=await system.db.select().from(experiments).where(and(eq(experiments.id,saved.json().id),eq(experiments.workspaceId,actor.workspaceId)));
      expect(experiment.frozen?.map(snapshot=>snapshot.systemPromptTemplate?.promptTemplateId)).toEqual(ids);
      // 参数归一化或复制后也不能依靠对象引用猜测属于 A 还是 B。
      const copied=await system.db.transaction(tx=>system.service.snapshot(tx,actor,deployment.id,payload,{...payload.variants[1].parameters},[{role:'user',content:payload.input}],payload.variants[1].systemPromptTemplate));
      expect(copied.systemPromptTemplate?.promptTemplateId).toBe(ids[1]);expect(copied.systemPromptTemplate?.promptTemplateVariables).toEqual({language:'英文'});
    }finally{for(const id of started)await request('POST',`/api/runs/${id}/cancel`);for(const id of ids)await request('DELETE',`/api/prompt-templates/${id}`);}
  });
});
