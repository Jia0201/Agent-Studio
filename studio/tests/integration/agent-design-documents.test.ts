import { randomUUID } from 'node:crypto';
import { afterAll,beforeAll,describe,expect,it } from 'vitest';
import { eq,inArray } from 'drizzle-orm';
import { loadEnvironment } from '../../scripts/cli';
import { connectDatabase } from '../../packages/database';
import * as t from '../../packages/database/schema';
import { AgentDesignDocuments } from '../../packages/domain/agent-design-documents';
import { initialAgentDraft } from '../../packages/domain/agent-applications';
import { initializeMobileHomeTemplates } from '../../packages/domain/mobile-home-templates';
import { DrizzleMobileHomePort } from '../../packages/domain/agent-mobile-home';
import { resolveExperienceCards } from '../../packages/domain/experience-cards';
import { agentApplicationHash as hash } from '../../packages/domain/agent-applications';
import { designDocumentSchema } from '../../packages/contracts/agent/design-documents';

// 专用测试库入口由 CLI 的隔离/TLS 检查约束；不使用 SQLite 或内存替代事务验收。
const {db,pool}=connectDatabase(loadEnvironment(true)),documents=new AgentDesignDocuments(db);
const tenantId=randomUUID(),workspaceId=randomUUID(),owner={workspaceId,userId:randomUUID()},other={workspaceId,userId:randomUUID()};
const card=designDocumentSchema.parse({kind:'result_card',name:'隔离卡片',description:'',type:'fields',tone:'neutral',fields:[{label:'金额',path:'amount'}],sampleData:{amount:0}});
beforeAll(async()=>{
  await db.insert(t.tenants).values({id:tenantId,name:'设计测试租户',createdByUserId:owner.userId});
  await db.insert(t.workspaces).values({id:workspaceId,tenantId,name:'设计文档专用测试空间'});
  for(const scope of [owner,other]){
    await db.insert(t.users).values({id:scope.userId,phone:`case-${scope.userId.slice(0,15)}`,passwordHash:'not-a-login-account'});
    await db.insert(t.tenantMemberships).values({id:randomUUID(),tenantId,userId:scope.userId,role:'member'});
    await db.insert(t.memberships).values({id:randomUUID(),...scope,role:'member'});
  }
});
afterAll(async()=>{
  try{
    for(const table of [t.agentEvents,t.agentRuns,t.agentApplicationCreationKeys,t.agentApplicationDrafts,t.agentApplications,t.agentResourceVersions,t.agentResources,t.auditEvents,t.memberships])await db.delete(table).where(eq(table.workspaceId,workspaceId));
    await db.delete(t.tenantMemberships).where(eq(t.tenantMemberships.tenantId,tenantId));
    await db.delete(t.tenants).where(eq(t.tenants.id,tenantId));
    await db.delete(t.users).where(inArray(t.users.id,[owner.userId,other.userId]));await db.delete(t.workspaces).where(eq(t.workspaces.id,workspaceId));
  }finally{await pool.end();}
});
describe('设计文档真实 MySQL 版本、权限和幂等（需要隔离测试库）',()=>{
  it('并发保存同键只创建一条配置，另一用户不可读不可更新',async()=>{
    const key=randomUUID(),results=await Promise.all([documents.save(owner,card,key),documents.save(owner,card,key)]),saved=results[0];
    expect(results[1]).toEqual(saved);
    expect((await documents.list(owner,'result_card')).items.filter(item=>item.id===saved.id)).toHaveLength(1);
    expect((await documents.list(other,'result_card')).items).toHaveLength(0);
    await expect(documents.versions(other,saved.id)).rejects.toMatchObject({statusCode:404});
    await expect(documents.save(other,card,randomUUID(),saved.id,1)).rejects.toMatchObject({statusCode:404});
    await expect(documents.save(owner,{...card,name:'不同内容'},key)).rejects.toMatchObject({code:'IDEMPOTENCY_CONFLICT'});
  });
  it('更新CAS、发布和回滚保留旧版本与当前草稿',async()=>{
    const first=await documents.save(owner,card,randomUUID()),second=await documents.save(owner,{...card,name:'新的草稿'},randomUUID(),first.id,1);
    await expect(documents.save(owner,card,randomUUID(),first.id,1)).rejects.toMatchObject({code:'REVISION_CONFLICT'});
    const publish=await documents.publish(owner,first.id,first.versionId,2,randomUUID());
    expect(publish.document.name).toBe('新的草稿');expect(publish.publishedVersionId).toBe(first.versionId);
    const newer=await documents.publish(owner,first.id,second.versionId,3,randomUUID());expect(newer.publishedVersionId).toBe(second.versionId);
    const back=await documents.publish(owner,first.id,first.versionId,4,randomUUID());expect(back.publishedVersionId).toBe(first.versionId);
    const versions=(await documents.versions(owner,first.id)).items;
    expect(versions.find(item=>item.id===first.versionId)?.document.name).toBe(card.name);expect(versions).toHaveLength(5);
  });
  it('模板使用是独立新草稿且网络重试不重复创建',async()=>{
    const definition=initialAgentDraft({name:'来源模板',goal:'保留角色，不复制私人凭据',kind:'single',templateKey:'single'});
    const template=designDocumentSchema.parse({kind:'application_template',name:'来源模板',goal:'保留角色',description:'',category:'general',definition});
    const saved=await documents.save(owner,template,randomUUID()),key=randomUUID();
    const copy=await documents.useTemplate(owner,saved.id,saved.versionId,'我的副本',key);
    expect(await documents.useTemplate(owner,saved.id,saved.versionId,'我的副本',key)).toEqual(copy);
    const [draft]=await db.select().from(t.agentApplicationDrafts).where(eq(t.agentApplicationDrafts.applicationId,copy.applicationId));
    expect(JSON.parse(draft.definition).members[0]).toMatchObject({deploymentId:null,skillVersionIds:[],mcpConnectionIds:[]});
    await expect(documents.useTemplate(other,saved.id,saved.versionId,'不可访问',randomUUID())).rejects.toMatchObject({statusCode:404});
  });
});

describe('独立首页及智能体验卡片（真实 MySQL，受控已完成运行）',()=>{
  it('默认模板并发初始化幂等、只读、个人副本无场景可发布',async()=>{
    const results=await Promise.all([initializeMobileHomeTemplates(db,owner),initializeMobileHomeTemplates(db,owner)]);
    expect(results.reduce((n,r)=>n+r.created,0)).toBe(3);
    const homes=(await documents.list(owner,'mobile_home')).items;expect(homes).toHaveLength(3);
    const home=homes[0],port=new DrizzleMobileHomePort(db);
    expect((await port.presentation(owner,home.id)).deploymentId).toBeNull();
    await expect(documents.save(owner,home.document,randomUUID(),home.id,1)).rejects.toMatchObject({code:'TEMPLATE_READ_ONLY'});
    const copy=await documents.save(owner,{...home.document,name:'自己的首页'},randomUUID());
    expect(copy.builtinTemplateKey).toBeNull();await port.validatePublish(owner,copy.id,copy.versionId);
    await documents.publish(owner,copy.id,copy.versionId,1,randomUUID());
    const published=await port.presentation(owner,copy.id);expect(published.document.applicationId).toBeNull();expect(published.cards).toEqual([]);
    await expect(port.prepare(owner,copy.id,{input:'未选智能体'},randomUUID())).rejects.toMatchObject({code:'APPLICATION_REQUIRED'});
    expect(await initializeMobileHomeTemplates(db,owner)).toEqual({created:0});
    expect((await documents.list(other,'mobile_home')).items).toHaveLength(0);
  });
  it('不绑定首页或Agent：按真实返回 cardId 解析已发布样式，冻结渲染并拒绝越权',async()=>{
    const definition=designDocumentSchema.parse({...card,cardId:'logistics-order card',fields:[{label:'数量',path:'count'},{label:'确认',path:'approved'}],sampleData:{count:999}});
    const style=await documents.save(owner,definition,randomUUID());
    await expect(documents.save(owner,definition,randomUUID())).rejects.toMatchObject({code:'CARD_ID_CONFLICT'});
    await documents.publish(owner,style.id,style.versionId,1,randomUUID());
    const runId=randomUUID(),snapshot='{}';
    await db.insert(t.agentRuns).values({id:runId,workspaceId,ownerUserId:owner.userId,sessionId:randomUUID(),executionIdentityId:randomUUID(),triggerType:'published_api',snapshot,snapshotHash:hash({}),schemaVersion:'agent-run/0.1.0',idempotencyKey:randomUUID(),requestHash:hash({}),status:'succeeded',nextEventSequence:2n,dispatchRevision:1,leaseEpoch:1n,expectedRuntimeDigest:'controlled-test'});
    const payload={result:{text:JSON.stringify({cardId:'logistics-order card',cardData:{count:0,approved:false}})}};
    await db.insert(t.agentEvents).values({id:randomUUID(),workspaceId,ownerUserId:owner.userId,runId,schemaVersion:'agent-event/0.1.0',eventType:'run.succeeded',eventSequence:1n,sourceId:'control-plane',sourceEventId:'finish',sourceSequence:0n,payload,payloadHash:hash(payload),completeness:'complete',occurredAt:new Date()});
    await expect(resolveExperienceCards(db,other,runId)).rejects.toMatchObject({statusCode:404});
    const result=await resolveExperienceCards(db,owner,runId);
    expect(result.missing).toEqual([]);expect(result.items[0]).toMatchObject({cardId:'logistics-order card',cardData:{count:0,approved:false},versionId:style.versionId,document:{sampleData:{}}});
    const next=await documents.save(owner,{...definition,name:'新的卡片样式'},randomUUID(),style.id,2);
    await documents.publish(owner,style.id,next.versionId,3,randomUUID());
    expect(await resolveExperienceCards(db,owner,runId)).toEqual(result);
    await documents.save(other,definition,randomUUID()); // 相同 cardId 在不同用户隔离
  });
});
