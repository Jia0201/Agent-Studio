import Fastify from 'fastify';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { Actor } from '../../apps/api/auth';
import { registerMobileHomeRoutes } from '../../apps/api/agents/mobile-home';
import { MobileHomeService, type MobileHomePort } from '../../packages/domain/agent-mobile-home';
import { AppError } from '../../packages/domain/security';

const id = '11111111-1111-4111-8111-111111111111', other = '22222222-2222-4222-8222-222222222222';
const actor: Actor = { userId: id, workspaceId: other, sessionId: id, role: 'member' };
const apps: ReturnType<typeof Fastify>[] = [];
async function fixture(loggedIn = true) {
  const app = Fastify({ logger: false }); apps.push(app); app.decorateRequest('actor', null); app.addHook('onRequest', async request => { request.actor = loggedIn ? actor : null; });
  const port = { presentation: vi.fn().mockResolvedValue({ homeId: id }), prepare: vi.fn(), finish: vi.fn(), session: vi.fn(), sessions: vi.fn().mockResolvedValue({ items: [] }) } satisfies MobileHomePort;
  const service = new MobileHomeService(port, { invoke: vi.fn() }, { listRuns: vi.fn() }), publish = vi.fn().mockResolvedValue({ id, publishedVersionId: other });
  registerMobileHomeRoutes(app, { service, publish, initialize:vi.fn().mockResolvedValue({created:3}) }); await app.ready(); return { app, port, publish };
}
afterEach(async () => { await Promise.all(apps.splice(0).map(app => app.close())); });
describe('手机首页 HTTP 合同（仅受控端口）', () => {
  it('未登录拒绝读取和执行', async () => { const { app, port } = await fixture(false); expect((await app.inject(`/api/studio/mobile-homes/${id}/published`)).statusCode).toBe(401); expect((await app.inject({ method: 'POST', url: `/api/studio/mobile-homes/${id}/runs`, payload: { input: '测试' } })).statusCode).toBe(401); expect(port.prepare).not.toHaveBeenCalled(); });
  it('身份取登录会话，不采用查询中伪造userId', async () => { const { app, port } = await fixture(); expect((await app.inject(`/api/studio/mobile-homes/${id}/published?userId=${other}`)).statusCode).toBe(200); expect(port.presentation).toHaveBeenCalledWith(actor, id); });
  it('运行要求幂等标识并拒绝未知写入字段', async () => { const { app, port } = await fixture(); const url = `/api/studio/mobile-homes/${id}/runs`; expect((await app.inject({ method: 'POST', url, payload: { input: '测试' } })).statusCode).toBe(400); expect((await app.inject({ method: 'POST', url, headers: { 'idempotency-key': 'mobile-test' }, payload: { input: '测试', userId: other } })).statusCode).toBe(400); expect(port.prepare).not.toHaveBeenCalled(); });
  it('发布固定版本独立于保存，并携带并发修订号', async () => { const { app, publish, port } = await fixture(); expect((await app.inject({ method: 'POST', url: `/api/studio/mobile-homes/${id}/publish`, headers: { 'idempotency-key': 'publish-1' }, payload: { versionId: other, expectedRevision: 3 } })).statusCode).toBe(200); expect(publish).toHaveBeenCalledWith(actor, id, other, 3, 'publish-1'); expect(port.prepare).not.toHaveBeenCalled(); });
  it('服务不可用不回退静态首页，不泄漏数据库详情', async () => { const { app, port } = await fixture(); port.presentation.mockRejectedValueOnce(new Error('mysql://user:private-secret@remote')); const response = await app.inject(`/api/studio/mobile-homes/${id}/published`); expect(response.statusCode).toBe(503); expect(response.json().code).toBe('MOBILE_HOME_UNAVAILABLE'); expect(response.body).not.toContain('private-secret'); expect(response.json()).not.toHaveProperty('document'); });
  it('跨用户对象不存在的业务状态保持404', async () => { const { app, port } = await fixture(); port.sessions.mockRejectedValueOnce(new AppError(404, '首页不存在', 'NOT_FOUND')); const response = await app.inject(`/api/studio/mobile-homes/${id}/sessions`); expect(response.statusCode).toBe(404); expect(response.json().code).toBe('NOT_FOUND'); });
});
