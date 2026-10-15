import Fastify from 'fastify';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { randomUUID } from 'node:crypto';
import { registerAgentApplicationRoutes } from '../../apps/api/agents/applications';
import type { Actor } from '../../apps/api/auth';
import { agentDraftDefinitionSchema, AGENT_APPLICATION_SCHEMA_VERSION, type AgentApplicationDetail, type CreateAgentApplication } from '../../packages/contracts/agent/applications';
import { agentApplicationHash, AgentApplicationError, initialAgentDraft, type AgentApplicationRepository } from '../../packages/domain/agent-applications';

const actor: Actor = { userId: randomUUID(), workspaceId: randomUUID(), role: 'member', sessionId: randomUUID() };
const input: CreateAgentApplication = { name: '售后助手', goal: '查询订单并回答问题', kind: 'single', templateKey: 'single' };
const definition = initialAgentDraft(input), id = randomUUID(), now = '2026-09-22T00:00:00.000Z';
const detail: AgentApplicationDetail = {
  application: { id, name: input.name, goal: input.goal, source: 'native', kind: 'single', templateKey: 'single', memberCount: 1, currentDraftRevision: 1, latestVersion: null, createdAt: now, updatedAt: now, status: 'draft' },
  draft: { applicationId: id, revision: 1, schemaVersion: AGENT_APPLICATION_SCHEMA_VERSION, definition, definitionHash: agentApplicationHash(definition), updatedAt: now },
};
const apps: ReturnType<typeof Fastify>[] = [];
async function harness(user: Actor | null = actor) {
  const app = Fastify({ logger: false }); apps.push(app);
  app.decorateRequest('actor', null);
  app.addHook('onRequest', async request => { request.actor = user; });
  const repository = {
    list: vi.fn().mockResolvedValue({ items: [detail.application], nextCursor: null }),
    get: vi.fn().mockResolvedValue(detail),
    create: vi.fn().mockResolvedValue(detail),
    saveDraft: vi.fn().mockResolvedValue({ ...detail, draft: { ...detail.draft, revision: 2 } }),
  } satisfies AgentApplicationRepository;
  registerAgentApplicationRoutes(app, repository);
  await app.ready();
  return { app, repository };
}
afterEach(async () => { await Promise.all(apps.splice(0).map(app => app.close())); });

describe('Agent 应用持久服务 HTTP 合同（注入仓库，不冒充真实数据库测试）', () => {
  it('未登录不能读写，普通成员以自身身份创建，响应不包含所有权和密钥', async () => {
    const guest = await harness(null);
    for (const method of ['GET', 'POST'] as const) {
      const response = await guest.app.inject({ method, url: '/api/agent-applications', ...(method === 'POST' ? { payload: input, headers: { 'Idempotency-Key': 'test-1' } } : {}) });
      expect(response.statusCode).toBe(401);
    }
    expect(guest.repository.create).not.toHaveBeenCalled(); expect(guest.repository.list).not.toHaveBeenCalled();
    const { app, repository } = await harness();
    const response = await app.inject({ method: 'POST', url: '/api/agent-applications', payload: input, headers: { 'Idempotency-Key': 'create-1' } });
    expect(response.statusCode).toBe(201); expect(response.headers.etag).toBe('"1"');
    expect(repository.create).toHaveBeenCalledWith(actor, input, 'create-1');
    expect(response.json()).toMatchObject({ application: { id, source: 'native', status: 'draft' }, draft: { revision: 1 } });
    expect(response.json()).toHaveProperty('requestId'); expect(response.body).not.toContain('ownerUserId');
  });

  it('拒绝请求自填归属、缺幂等键以及错误模板组合，不调用仓库', async () => {
    const { app, repository } = await harness();
    for (const payload of [{ ...input, ownerUserId: randomUUID() }, { ...input, workspaceId: randomUUID() }, { ...input, templateKey: 'supervisor' }]) {
      expect((await app.inject({ method: 'POST', url: '/api/agent-applications', payload, headers: { 'Idempotency-Key': 'create-1' } })).statusCode).toBe(400);
    }
    expect((await app.inject({ method: 'POST', url: '/api/agent-applications', payload: input })).statusCode).toBe(400);
    expect(repository.create).not.toHaveBeenCalled();
  });

  it('列表过滤只接受合同字段并传入登录scope，分页限制不被绕过', async () => {
    const { app, repository } = await harness();
    const response = await app.inject('/api/agent-applications?source=native&search=%E5%94%AE%E5%90%8E&limit=20');
    expect(response.statusCode).toBe(200); expect(repository.list).toHaveBeenCalledWith(actor, { source: 'native', search: '售后', limit: 20 });
    expect(response.json()).toMatchObject({ items: [{ id }], nextCursor: null });
    for (const query of ['source=platform', 'limit=10000', `ownerUserId=${randomUUID()}`]) expect((await app.inject(`/api/agent-applications?${query}`)).statusCode).toBe(400);
  });

  it('详情与CAS成功返回修订ETag；不存在对象不会暴露草稿', async () => {
    const { app, repository } = await harness();
    expect((await app.inject(`/api/agent-applications/${id}`)).headers.etag).toBe('"1"');
    const response = await app.inject({ method: 'PATCH', url: `/api/agent-applications/${id}/draft`, headers: { 'If-Match': '"1"' }, payload: { definition } });
    expect(response.statusCode).toBe(200); expect(response.headers.etag).toBe('"2"');
    expect(repository.saveDraft).toHaveBeenCalledWith(actor, id, 1, definition, undefined);
    repository.get.mockRejectedValueOnce(new AgentApplicationError(404, 'NOT_FOUND', 'Agent 应用不存在'));
    const missing = await app.inject(`/api/agent-applications/${randomUUID()}`);
    expect(missing.statusCode).toBe(404); expect(missing.json()).not.toHaveProperty('draft');
  });

  it('多智能体名称可独立提交，空名称和超长名称不能保存', async () => {
    const { app, repository } = await harness();
    const multi = initialAgentDraft({ ...input, kind: 'multi', templateKey: 'parallel' });
    const base = { method: 'PATCH' as const, url: `/api/agent-applications/${id}/draft`, headers: { 'If-Match': '1' } };
    const response = await app.inject({ ...base, payload: { definition: multi, applicationName: '  订单服务团队  ' } });
    expect(response.statusCode).toBe(200);
    expect(repository.saveDraft).toHaveBeenCalledWith(actor, id, 1, multi, '订单服务团队');
    for (const applicationName of [' ', '长'.repeat(81)]) {
      expect((await app.inject({ ...base, payload: { definition: multi, applicationName } })).statusCode).toBe(400);
    }
    expect(repository.saveDraft).toHaveBeenCalledTimes(1);
  });

  it('CAS缺失/非法不会保存，过期修订409带当前revision而不回传秘密正文', async () => {
    const { app, repository } = await harness();
    const base = { method: 'PATCH' as const, url: `/api/agent-applications/${id}/draft`, payload: { definition } };
    expect((await app.inject(base)).statusCode).toBe(428);
    for (const value of ['*', '0', 'W/"1"', '"1', '1"', '1.5']) expect((await app.inject({ ...base, headers: { 'If-Match': value } })).statusCode).toBe(400);
    expect(repository.saveDraft).not.toHaveBeenCalled();
    repository.saveDraft.mockRejectedValueOnce(new AgentApplicationError(409, 'REVISION_CONFLICT', '草稿已变化', { currentRevision: 3 }));
    const conflict = await app.inject({ ...base, headers: { 'If-Match': '1' } });
    expect(conflict.statusCode).toBe(409); expect(conflict.json()).toMatchObject({ code: 'REVISION_CONFLICT', details: { currentRevision: 3 }, retryable: false });
    expect(conflict.json()).not.toHaveProperty('draft');
  });

  it('幂等冲突409和数据库失败503可区分，数据库异常不泄漏连接信息', async () => {
    const { app, repository } = await harness();
    repository.create.mockRejectedValueOnce(new AgentApplicationError(409, 'IDEMPOTENCY_CONFLICT', '相同幂等键已用于不同创建请求'));
    const response = await app.inject({ method: 'POST', url: '/api/agent-applications', payload: input, headers: { 'Idempotency-Key': 'same-key' } });
    expect(response.statusCode).toBe(409); expect(response.json().code).toBe('IDEMPOTENCY_CONFLICT');
    repository.list.mockRejectedValueOnce(new Error('mysql://secret:password@database.internal/private'));
    const failed = await app.inject('/api/agent-applications');
    expect(failed.statusCode).toBe(503); expect(failed.json().code).toBe('AGENT_STORAGE_UNAVAILABLE');
    expect(failed.body).not.toContain('password'); expect(failed.body).not.toContain('database.internal');
    expect(failed.json()).not.toHaveProperty('items');
  });

  it('畸形JSON与超限正文保留客户端错误，不误报数据库不可用', async () => {
    const { app, repository } = await harness();
    const malformed = await app.inject({ method: 'POST', url: '/api/agent-applications', headers: { 'Content-Type': 'application/json', 'Idempotency-Key': 'bad-json' }, payload: '{"name":' });
    expect(malformed.statusCode).toBe(400); expect(malformed.json().retryable).toBe(false);
    const oversized = await app.inject({ method: 'POST', url: '/api/agent-applications', headers: { 'Idempotency-Key': 'too-large' }, payload: { ...input, goal: 'x'.repeat(20_000) } });
    expect(oversized.statusCode).toBe(413); expect(oversized.json().retryable).toBe(false);
    expect(repository.create).not.toHaveBeenCalled();
  });

  it('草稿不接收可执行脚本或任意额外字段；成员标识与资源引用不重复', async () => {
    expect(agentDraftDefinitionSchema.safeParse({ ...definition, execute: 'eval(...)' }).success).toBe(false);
    expect(agentDraftDefinitionSchema.safeParse({ ...definition, members: [{ ...definition.members[0], code: 'eval(...)' }] }).success).toBe(false);
    expect(agentDraftDefinitionSchema.safeParse({ kind: 'multi', templateKey: 'parallel', members: [definition.members[0], definition.members[0]] }).success).toBe(false);
    const duplicate = randomUUID();
    expect(agentDraftDefinitionSchema.safeParse({ ...definition, members: [{ ...definition.members[0], skillVersionIds: [duplicate, duplicate] }] }).success).toBe(false);
  });

  it('模板只生成待配置成员，不预填模型/工具/模拟执行结果，规范hash不依赖字段顺序', () => {
    for (const templateKey of ['sequential', 'parallel', 'supervisor'] as const) {
      const draft = initialAgentDraft({ ...input, kind: 'multi', templateKey });
      expect(draft.members).toHaveLength(2);
      for (const member of draft.members) expect(member).toMatchObject({ deploymentId: null, skillVersionIds: [], mcpConnectionIds: [] });
      expect(agentDraftDefinitionSchema.safeParse(draft).success).toBe(true);
    }
    expect(agentApplicationHash({ zero: 0, enabled: false })).toBe(agentApplicationHash({ enabled: false, zero: 0 }));
    expect(agentApplicationHash({ zero: 0 })).not.toBe(agentApplicationHash({}));
  });
});
