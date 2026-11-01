import { randomUUID } from 'node:crypto';
import { afterAll, describe, expect, it } from 'vitest';
import { and, eq, inArray } from 'drizzle-orm';
import { loadEnvironment } from '../../scripts/cli';
import { connectDatabase, auditEvents } from '../../packages/database/index';
import { agentApplications, agentApplicationDrafts, agentApplicationCreationKeys } from '../../packages/database/agent-schema';
import { DrizzleAgentApplicationRepository } from '../../packages/domain/agent-application-repository';

// 每轮独立 scope；不枚举、清理共享测试库中其他账户的数据。
const env=loadEnvironment(true);
const {db,pool}=connectDatabase({...env,MYSQL_CONNECTION_LIMIT:4});
const repo=new DrizzleAgentApplicationRepository(db);
const scope={workspaceId:randomUUID(),userId:randomUUID()};
const other={...scope,userId:randomUUID()};
const created:string[]=[];
const input={name:'Agent 数据库验收',goal:'验证真实持久草稿与并发隔离，不执行模型',kind:'multi' as const,templateKey:'parallel' as const};

afterAll(async()=>{
  try{
    if(created.length){
      await db.delete(auditEvents).where(and(eq(auditEvents.workspaceId,scope.workspaceId),inArray(auditEvents.targetId,created)));
      await db.delete(agentApplicationDrafts).where(and(eq(agentApplicationDrafts.workspaceId,scope.workspaceId),inArray(agentApplicationDrafts.applicationId,created)));
      await db.delete(agentApplicationCreationKeys).where(and(eq(agentApplicationCreationKeys.workspaceId,scope.workspaceId),inArray(agentApplicationCreationKeys.applicationId,created)));
      await db.delete(agentApplications).where(and(eq(agentApplications.workspaceId,scope.workspaceId),inArray(agentApplications.id,created)));
    }
  }finally{await pool.end();}
});

describe('Agent 应用真实 MySQL 持久化',()=>{
  it('并发重复创建只产生一个应用，相同键不同内容冲突，账户间独立',async()=>{
    const key=randomUUID();
    const results=await Promise.all(Array.from({length:4},()=>repo.create(scope,input,key)));
    const id=results[0].application.id;created.push(id);
    expect(new Set(results.map(result=>result.application.id)).size).toBe(1);
    expect((await repo.list(scope,{limit:30})).items.map(item=>item.id)).toEqual([id]);
    await expect(repo.create(scope,{...input,name:'不能静默改写'},key)).rejects.toMatchObject({statusCode:409,code:'IDEMPOTENCY_CONFLICT'});
    expect((await repo.list(other,{limit:30})).items).toHaveLength(0);
    await expect(repo.get(other,id)).rejects.toMatchObject({statusCode:404});
    const separate=await repo.create(other,input,key);created.push(separate.application.id);
    expect(separate.application.id).not.toBe(id);
  });

  it('仓库重新实例化后草稿仍在，两个页面竞争保存只允许一个 revision 成功',async()=>{
    const detail=await repo.create(scope,{...input,name:'并发保存'},randomUUID());created.push(detail.application.id);
    const reopened=new DrizzleAgentApplicationRepository(db);
    expect((await reopened.get(scope,detail.application.id)).draft.definition).toEqual(detail.draft.definition);
    const updates=await Promise.allSettled(['页面甲','页面乙'].map(prompt=>repo.saveDraft(scope,detail.application.id,1,{
      ...detail.draft.definition,members:detail.draft.definition.members.map((member,index)=>index===0?{...member,systemPrompt:prompt}:member),
    })));
    expect(updates.filter(result=>result.status==='fulfilled')).toHaveLength(1);
    const rejected=updates.find(result=>result.status==='rejected') as PromiseRejectedResult;
    expect(rejected.reason).toMatchObject({code:'REVISION_CONFLICT',statusCode:409});
    const saved=await reopened.get(scope,detail.application.id);
    expect(saved.draft.revision).toBe(2);
    expect(['页面甲','页面乙']).toContain(saved.draft.definition.members[0].systemPrompt);
    await expect(repo.saveDraft(other,detail.application.id,2,saved.draft.definition)).rejects.toMatchObject({statusCode:404});
  });

  it('单智能体同事务同步名称，支持 80 字符，旧修订和非法引用不会改名',async()=>{
    const detail=await repo.create(scope,{...input,name:'创建一个客服 Agent',kind:'single',templateKey:'single'},randomUUID());created.push(detail.application.id);
    expect(detail.draft.definition.members[0].name).toBe(detail.application.name);
    const definition={...detail.draft.definition,members:[{...detail.draft.definition.members[0],name:'智能客服助手“小智”'}]};
    const saved=await repo.saveDraft(scope,detail.application.id,1,definition,'忽略独立名称');
    expect(saved.application.name).toBe('智能客服助手“小智”');
    expect((await repo.list(scope,{search:'智能客服助手',limit:30})).items.map(item=>item.id)).toContain(detail.application.id);
    await expect(repo.saveDraft(scope,detail.application.id,1,{...definition,members:[{...definition.members[0],name:'过期改名'}]})).rejects.toMatchObject({code:'REVISION_CONFLICT'});
    await expect(repo.saveDraft(scope,detail.application.id,2,{...definition,members:[{...definition.members[0],name:'非法改名',deploymentId:randomUUID()}]})).rejects.toMatchObject({code:'MODEL_NOT_FOUND'});
    expect((await repo.get(scope,detail.application.id)).application.name).toBe('智能客服助手“小智”');
    const maxName='智'.repeat(80);
    expect((await repo.saveDraft(scope,detail.application.id,2,{...definition,members:[{...definition.members[0],name:maxName}]})).application.name).toBe(maxName);
    await expect(repo.saveDraft(other,detail.application.id,3,definition)).rejects.toMatchObject({statusCode:404});
  });

  it('多智能体独立命名和成员重命名互不覆盖，兼容旧客户端，转为单智能体后跟随唯一成员',async()=>{
    const detail=await repo.create(scope,{...input,name:'订单服务团队'},randomUUID());created.push(detail.application.id);
    const changed={...detail.draft.definition,members:detail.draft.definition.members.map((member,index)=>({...member,name:'成员'+index}))};
    const named=await repo.saveDraft(scope,detail.application.id,1,changed,'售后协作团队');
    expect(named.application.name).toBe('售后协作团队');
    const legacy=await repo.saveDraft(scope,detail.application.id,2,changed);
    expect(legacy.application.name).toBe('售后协作团队');
    await expect(repo.saveDraft(scope,detail.application.id,3,changed,' ')).rejects.toThrow();
    expect((await repo.get(scope,detail.application.id)).draft.revision).toBe(3);
    const single=await repo.saveDraft(scope,detail.application.id,3,{kind:'single',templateKey:'single',members:[changed.members[1]]});
    expect(single.application.name).toBe('成员1');
  });

  it('搜索及分页来自数据库，非法模型引用不会更新草稿',async()=>{
    const detail=await repo.create(scope,{...input,name:'过滤_%_精确'},randomUUID());created.push(detail.application.id);
    const filtered=await repo.list(scope,{search:'_%_',limit:30});
    expect(filtered.items.map(item=>item.id)).toEqual([detail.application.id]);
    const first=await repo.list(scope,{limit:1});expect(first.nextCursor).not.toBeNull();
    const second=await repo.list(scope,{limit:1,cursor:first.nextCursor!});
    expect(second.items[0].id).not.toBe(first.items[0].id);
    await expect(repo.list(other,{limit:1,cursor:first.nextCursor!})).rejects.toMatchObject({code:'INVALID_CURSOR'});
    await expect(repo.saveDraft(scope,detail.application.id,1,{...detail.draft.definition,members:detail.draft.definition.members.map((member,index)=>index===0?{...member,deploymentId:randomUUID()}:member)})).rejects.toMatchObject({code:'MODEL_NOT_FOUND'});
    expect((await repo.get(scope,detail.application.id)).draft.revision).toBe(1);
  });
});
