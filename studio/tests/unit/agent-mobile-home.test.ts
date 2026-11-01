import { beforeEach, describe, expect, it, vi } from 'vitest';
import { mobileHomeSchema, readCardField } from '../../packages/contracts/agent/design-documents';
import { mobilePresentationSchema, mobileRunInputSchema, mobileResultData, type MobileBinding, type MobilePresentation } from '../../packages/contracts/agent/mobile-home';
import { MobileHomeService, type MobileHomePort } from '../../packages/domain/agent-mobile-home';
import type { AgentRunView } from '../../packages/contracts/agent/executions';
import { AppError } from '../../packages/domain/security';

const ids = Array.from({ length: 9 }, (_, index) => `${index + 1}1111111-1111-4111-8111-111111111111`);
const scope = { userId: ids[0], workspaceId: ids[1] }, homeId = ids[2], versionId = ids[3], deploymentId = ids[4];
const document = mobileHomeSchema.parse({ kind: 'mobile_home', name: '服务助手', applicationId: ids[5], style: 'chatgpt', title: '有什么可以帮您？', description: '', inputPlaceholder: '输入消息', questions: ['查询状态'], showHistory: true, showAttachments: false, showVoice: false, cardVersionIds: [] });
const presentation: MobilePresentation = { homeId, versionId, revision: 1, deploymentId, document, cards: [] };
const binding: MobileBinding = { id: ids[6], kind: 'mobile-home-session', homeId, homeVersionId: versionId, deploymentId, requestHash: 'frozen', idempotencyKey: 'request-1', sessionId: null, firstRunId: null };
const run: AgentRunView = { id: ids[7], sessionId: ids[8], applicationVersionId: ids[5], input: '查询', status: 'queued', result: null, errorCode: null, safeMessage: null, lastSequence: '0', createdAt: '2026-09-27T00:00:00Z' };
function fixture() {
  const port = { presentation: vi.fn().mockResolvedValue(presentation), prepare: vi.fn().mockResolvedValue(binding), finish: vi.fn().mockResolvedValue(undefined), session: vi.fn().mockResolvedValue({ ...binding, sessionId: run.sessionId }), sessions: vi.fn().mockResolvedValue({ items: [] }) } satisfies MobileHomePort;
  const release = { invoke: vi.fn().mockResolvedValue(run) }, execution = { listRuns: vi.fn().mockResolvedValue([run]) };
  return { port, release, execution, service: new MobileHomeService(port, release, execution) };
}
beforeEach(() => vi.clearAllMocks());
describe('手机首页正式调用编排（受控端口；不代表MySQL或Live验证）', () => {
  it('读取已发布首页不创建运行、不消耗模型调用', async () => { const { service, release, port } = fixture(); expect(await service.published(scope, homeId)).toEqual(presentation); expect(port.presentation).toHaveBeenCalledWith(scope, homeId); expect(release.invoke).not.toHaveBeenCalled(); });
  it('先持久冻结首页，经过已有发布入口，再保存真实session，不调用草稿compile', async () => {
    const { service, release, port } = fixture(); expect(await service.invoke(scope, homeId, { input: '查询' }, 'request-1')).toEqual({ run, presentation });
    expect(port.prepare).toHaveBeenCalledWith(scope, homeId, { input: '查询' }, 'request-1'); expect(port.presentation).toHaveBeenCalledWith(scope, homeId, versionId, deploymentId);
    expect(release.invoke).toHaveBeenCalledWith(scope, deploymentId, { input: '查询' }, 'mobile:request-1'); expect(port.finish).toHaveBeenCalledWith(scope, binding, run);
    expect(port.prepare.mock.invocationCallOrder[0]).toBeLessThan(release.invoke.mock.invocationCallOrder[0]); expect(release.invoke.mock.invocationCallOrder[0]).toBeLessThan(port.finish.mock.invocationCallOrder[0]);
  });
  it('旧会话读取固定首页与卡片版本，不采用新发布版本', async () => {
    const { service, port, execution, release } = fixture(); const result = await service.session(scope, homeId, run.sessionId);
    expect(port.presentation).toHaveBeenCalledWith(scope, homeId, versionId, deploymentId); expect(execution.listRuns).toHaveBeenCalledWith(scope, document.applicationId, run.sessionId); expect(result.runs).toEqual([run]); expect(release.invoke).not.toHaveBeenCalled();
  });
  it('新轮次保留原session，由已有发布机制固定原release', async () => {
    const { service, release, port } = fixture(); port.prepare.mockResolvedValueOnce({ ...binding, sessionId: run.sessionId });
    await service.invoke(scope, homeId, { input: '下一问', sessionId: run.sessionId }, 'request-2');
    expect(release.invoke).toHaveBeenCalledWith(scope, deploymentId, { input: '下一问', sessionId: run.sessionId }, 'mobile:request-2');
  });
  it('跨账户或其他首页会话拒绝时不访问下游发布入口', async () => {
    const { service, release, execution, port } = fixture(); port.prepare.mockRejectedValueOnce(new AppError(404, '会话不存在', 'SESSION_NOT_FOUND'));
    await expect(service.invoke(scope, homeId, { input: '查询', sessionId: run.sessionId }, 'wrong')).rejects.toMatchObject({ code: 'SESSION_NOT_FOUND' }); expect(release.invoke).not.toHaveBeenCalled(); expect(execution.listRuns).not.toHaveBeenCalled();
  });
  it('上游提交未知不自动重发、不伪造成功或归档session', async () => {
    const { service, release, port } = fixture(); release.invoke.mockRejectedValueOnce(new Error('connection interrupted'));
    await expect(service.invoke(scope, homeId, { input: '查询' }, 'same-key')).rejects.toThrow(); expect(release.invoke).toHaveBeenCalledTimes(1); expect(port.finish).not.toHaveBeenCalled();
  });
  it('运行已提交但绑定写回失败时，显式核对复用同一发布幂等键', async () => {
    const { service, release, port } = fixture(); port.finish.mockRejectedValueOnce(new Error('storage unavailable'));
    await expect(service.invoke(scope, homeId, { input: '查询' }, 'same-key')).rejects.toThrow(); expect(release.invoke).toHaveBeenCalledTimes(1);
    expect((await service.invoke(scope, homeId, { input: '查询' }, 'same-key')).run.id).toBe(run.id); expect(release.invoke.mock.calls.map(call => call[3])).toEqual(['mobile:same-key', 'mobile:same-key']);
  });
  it('未发布、损坏版本、无发布应用入口均不能降级使用草稿', async () => {
    for (const code of ['HOME_NOT_PUBLISHED', 'CONTENT_HASH_MISMATCH', 'APPLICATION_NOT_DEPLOYED', 'CARD_NOT_PUBLISHED']) { const { service, port, release } = fixture(); port.presentation.mockRejectedValueOnce(new AppError(409, '版本不可用', code)); await expect(service.invoke(scope, homeId, { input: '查询' }, code)).rejects.toMatchObject({ code }); expect(release.invoke).not.toHaveBeenCalled(); }
  });
  it('拒绝启用未实现上传语音、超量提问、伪造所有权字段', () => {
    expect(mobileHomeSchema.safeParse({ ...document, showAttachments: true }).success).toBe(false); expect(mobileHomeSchema.safeParse({ ...document, showVoice: true }).success).toBe(false);
    expect(mobileHomeSchema.safeParse({ ...document, questions: Array(7).fill('问题') }).success).toBe(false);
    expect(mobileRunInputSchema.safeParse({ input: '问题', ownerUserId: scope.userId }).success).toBe(false); expect(mobileRunInputSchema.safeParse({ input: '  ' }).success).toBe(false);
  });
  it('结果卡只读取真实结果，缺失字段不以样例补值', () => {
    expect(readCardField({ text: '真实回复' }, 'status')).toBe('未提供'); expect(readCardField({ text: '真实回复', count: 0 }, 'count')).toBe('0');
    expect(mobilePresentationSchema.safeParse({ ...presentation, deploymentId: 'prototype-fake' }).success).toBe(false);
  });
  it('仅完整JSON对象可以成为卡片数据，代码块及表达式不执行', () => {
    expect(mobileResultData({ text: '{"count":0,"enabled":false,"name":"<script>x</script>"}' })).toEqual({ count: 0, enabled: false, name: '<script>x</script>' });
    for (const text of ['```json\n{"count":1}\n```', 'alert(1)', '[1,2]', 'null', '42']) expect(mobileResultData({ text })).toEqual({ text });
    expect(readCardField(mobileResultData({ text: '{"__proto__":{"secret":1}}' }), '__proto__.secret')).toBe('未提供');
  });
});
