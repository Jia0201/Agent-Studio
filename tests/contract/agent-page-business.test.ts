import Fastify from 'fastify';
import { randomUUID } from 'node:crypto';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ZodError } from 'zod';
import { registerAgentTestingRoutes } from '../../apps/api/agents/testing';
import { registerDesignDocumentRoutes } from '../../apps/api/agents/design-documents';
import { AppError } from '../../packages/domain/security';
import type { Actor } from '../../apps/api/auth';
import type { AgentTesting } from '../../packages/domain/agent-testing';
import type { AgentDesignDocuments } from '../../packages/domain/agent-design-documents';
const actor:Actor={userId:randomUUID(),workspaceId:randomUUID(),sessionId:randomUUID(),role:'member'},id=randomUUID();
const apps:ReturnType<typeof Fastify>[]=[];
async function setup(auth=true){
  const app=Fastify({logger:false});apps.push(app);app.decorateRequest('actor',null);app.addHook('onRequest',async request=>{request.actor=auth?actor:null;});
  app.setErrorHandler((error,_request,reply)=>reply.code(error instanceof ZodError?400:error instanceof AppError?error.statusCode:500).send({code:error instanceof AppError?error.code:'INVALID_REQUEST'}));
  const tests={list:vi.fn().mockResolvedValue({items:[]}),save:vi.fn().mockResolvedValue({id}),start:vi.fn().mockResolvedValue({id}),batch:vi.fn().mockResolvedValue({id,items:[]})} satisfies Pick<AgentTesting,'list'|'save'|'start'|'batch'>;
  const docs={list:vi.fn().mockResolvedValue({items:[]}),save:vi.fn().mockResolvedValue({id}),versions:vi.fn().mockResolvedValue({items:[]}),publish:vi.fn().mockResolvedValue({id}),useTemplate:vi.fn().mockResolvedValue({applicationId:id})} satisfies Pick<AgentDesignDocuments,'list'|'save'|'versions'|'publish'|'useTemplate'>;
  registerAgentTestingRoutes(app,tests);registerDesignDocumentRoutes(app,docs);await app.ready();return {app,tests,docs};
}
afterEach(async()=>{await Promise.all(apps.splice(0).map(app=>app.close()));});
describe('页面业务 HTTP 合同（受控仓库，非MySQL/Live）',()=>{
  it('未登录不能读取测试集或设计文档',async()=>{
    const {app,tests,docs}=await setup(false);
    expect((await app.inject(`/api/agent-applications/${id}/test-suites`)).statusCode).toBe(401);
    expect((await app.inject('/api/studio/design-documents?kind=result_card')).statusCode).toBe(401);
    expect(tests.list).not.toHaveBeenCalled();expect(docs.list).not.toHaveBeenCalled();
  });
  it('读取列表将登录scope传给仓库，不信任query中的userId',async()=>{
    const {app,docs}=await setup();await app.inject(`/api/studio/design-documents?kind=result_card&userId=${randomUUID()}`);
    expect(docs.list).toHaveBeenCalledWith(actor,'result_card');
  });
  it('结果卡保存要求幂等键和安全映射，不接受跨所有者字段',async()=>{
    const {app,docs}=await setup(),payload={kind:'result_card',name:'我的卡片',description:'',type:'fields',tone:'neutral',fields:[{label:'值',path:'result.value'}],sampleData:{}};
    const request={method:'POST' as const,url:'/api/studio/design-documents',payload};
    expect((await app.inject(request)).statusCode).toBe(400);
    expect((await app.inject({...request,headers:{'Idempotency-Key':'card-key'},payload:{...payload,ownerUserId:randomUUID()}})).statusCode).toBe(400);
    expect((await app.inject({...request,headers:{'Idempotency-Key':'card-key'},payload:{...payload,fields:[{label:'x',path:'__proto__.x'}]}})).statusCode).toBe(400);
    expect(docs.save).not.toHaveBeenCalled();
    expect((await app.inject({...request,headers:{'Idempotency-Key':'card-key'}})).statusCode).toBe(200);
    expect(docs.save).toHaveBeenCalledWith(actor,payload,'card-key');
  });
  it('发布只交给版本仓库，拒绝跳过修订号，不调用执行服务',async()=>{
    const {app,docs,tests}=await setup(),versionId=randomUUID();
    expect((await app.inject({method:'POST',url:`/api/studio/design-documents/${id}/publish`,headers:{'Idempotency-Key':'publish-key'},payload:{versionId,expectedRevision:2}})).statusCode).toBe(200);
    expect(docs.publish).toHaveBeenCalledWith(actor,id,versionId,2,'publish-key');expect(tests.start).not.toHaveBeenCalled();
    expect((await app.inject({method:'POST',url:`/api/studio/design-documents/${id}/publish`,headers:{'Idempotency-Key':'other'},payload:{versionId}})).statusCode).toBe(400);
  });
  it('测试提交必须提供准确数量声明及幂等键，202不是成功完成',async()=>{
    const {app,tests}=await setup(),payload={suiteVersionId:id,candidateVersionId:randomUUID(),confirmedRunCount:2};
    const response=await app.inject({method:'POST',url:'/api/agent-test-batches',headers:{'Idempotency-Key':'batch-key'},payload});
    expect(response.statusCode).toBe(202);expect(tests.start).toHaveBeenCalledWith(actor,payload,'batch-key');expect(response.json().status).toBeUndefined();
    tests.start.mockRejectedValueOnce(new AppError(400,'数量不匹配','TEST_COUNT_MISMATCH'));
    expect((await app.inject({method:'POST',url:'/api/agent-test-batches',headers:{'Idempotency-Key':'batch-key'},payload})).json().code).toBe('TEST_COUNT_MISMATCH');
  });
  it('草稿冲突和跨账户404保持仓库错误，不伪装保存成功',async()=>{
    const {app,tests,docs}=await setup();tests.batch.mockRejectedValueOnce(new AppError(404,'不存在','NOT_FOUND'));docs.versions.mockRejectedValueOnce(new AppError(404,'不存在','NOT_FOUND'));
    expect((await app.inject(`/api/agent-test-batches/${id}`)).statusCode).toBe(404);expect((await app.inject(`/api/studio/design-documents/${id}/versions`)).statusCode).toBe(404);
  });
});
