import { randomUUID } from 'node:crypto';
import { getTableName } from 'drizzle-orm';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { Database, attempts, runs } from '../../packages/database/index';
import type { Env } from '../../packages/domain/env';
import type { ExecutionContext } from '../../packages/model-executor/index';
import { AppError } from '../../packages/domain/security';
import { modelScopeRevocation } from '../../packages/domain/tenant-model-execution';

const doubles = vi.hoisted(() => ({ access: vi.fn(), execute: vi.fn(), poll: vi.fn(), add: vi.fn(), fetch: vi.fn() }));
vi.mock('../../packages/domain/tenant-repository', () => ({ assertWorkspaceExecutionAccess: doubles.access }));
vi.mock('../../packages/model-executor/index', () => ({ execute: doubles.execute, pollVideo: doubles.poll }));
vi.mock('../../packages/model-executor/network', () => ({ safeFetch: doubles.fetch }));
vi.mock('bullmq', () => ({ Queue: class { on() {} add = doubles.add; async close() {} }, Worker: class {} }));
vi.mock('../../packages/domain/assets', () => ({ AssetStore: class { storage = { close() {} }; } }));
import { Engine } from '../../apps/worker/engine';

type Write = { kind: string; table: string; data?: Record<string, unknown> };
function database(rows: unknown[][]) {
  const remaining = [...rows], writes: Write[] = [];
  const build = (kind: string, table?: Parameters<typeof getTableName>[0]) => {
    const record: Write = { kind, table: table ? getTableName(table) : '' };
    if (kind !== 'select') writes.push(record);
    const query = {
      from(value: Parameters<typeof getTableName>[0]) { record.table = getTableName(value); return query; },
      where() { return query; }, for() { return query; }, orderBy() { return query; }, limit() { return query; },
      set(data: Record<string, unknown>) { record.data = data; return query; }, values(data: Record<string, unknown>) { record.data = data; return query; },
      then(resolve: (value: unknown) => unknown, reject: (reason: unknown) => unknown) {
        if (kind === 'select' && !remaining.length) return Promise.reject(new Error('缺少查询脚本：' + record.table)).then(resolve, reject);
        return Promise.resolve(kind === 'select' ? remaining.shift() : [{ affectedRows: 1 }]).then(resolve, reject);
      },
    }; return query;
  };
  const raw = { select: () => build('select'), update: (table: Parameters<typeof getTableName>[0]) => build('update', table), insert: (table: Parameters<typeof getTableName>[0]) => build('insert', table), transaction: (callback: (value: unknown) => Promise<unknown>) => callback(raw) };
  return { db: raw as unknown as Database, writes, remaining: () => remaining.length };
}
const workspaceId = randomUUID(), userId = randomUUID(), runId = randomUUID(), attemptId = randomUUID();
const attempt = (changes: Partial<typeof attempts.$inferSelect> = {}): typeof attempts.$inferSelect => ({ id: attemptId, workspaceId, runId, status: 'queued', text: '必须保留的部分回答', result: null, error: null, request: null, usage: null, providerJobId: null, providerRequestId: null, leaseUntil: null, startedAt: null, completedAt: null, createdAt: new Date(), ...changes });
const run = { id: runId, userId, workspaceId, attemptId } as typeof runs.$inferSelect;
const engines: Engine[] = [];
function engine(rows: unknown[][]) {
  const fixture = database(rows), value = new Engine(fixture.db, { REDIS_TLS_MODE: 'disabled', REDIS_KEY_PREFIX: 'ai-studio:test:tenant-unit' } as Env);
  engines.push(value); return { engine: value, ...fixture };
}
beforeEach(() => { vi.clearAllMocks(); doubles.access.mockRejectedValue(new AppError(403, '资格已撤销', 'EXECUTION_SCOPE_REVOKED')); });
afterEach(async () => { for (const instance of engines.splice(0)) await instance.close(); });
describe('原模型 Worker 租户撤权（受控数据库与执行器，不联网）', () => {
  it('未来查单交给队列精确定时，不必等待下一次 30 秒补偿扫描',async()=>{
    vi.useFakeTimers();doubles.access.mockResolvedValue(undefined);
    try{
      const a=attempt({status:'submitted',providerJobId:'known-task'}),outbox={id:randomUUID(),workspaceId,attemptId,kind:'poll',availableAt:new Date(Date.now()+2000)};
      const fixture=engine([[],[],[outbox],[a],[run],[]]);
      await fixture.engine.tick();
      expect(doubles.add).toHaveBeenCalledWith('poll',{attemptId},expect.objectContaining({jobId:outbox.id,delay:2000,attempts:1}));
      expect(fixture.remaining()).toBe(0);
    }finally{vi.useRealTimers();}
  });
  it('未开始任务标记失败；已开始或已有上游ID保留结果未知，绝不冒充用户取消', () => {
    expect(modelScopeRevocation(attempt())).toMatchObject({ status: 'failed' });
    for (const value of [attempt({ status: 'running' }), attempt({ startedAt: new Date() }), attempt({ providerJobId: 'retained-upstream-id' })]) {
      expect(modelScopeRevocation(value)).toMatchObject({ status: 'submitting_unknown' });
      expect(modelScopeRevocation(value).error).toContain('不代表上游已取消');
    }
  });
  it('排队任务撤权后不解密、不提交模型、不开启轮询，也不清空已生成内容', async () => {
    const a = attempt(), fixture = engine([[a], [run], [run], [a]]);
    await fixture.engine.process(a.id);
    expect(doubles.access).toHaveBeenCalledWith(expect.anything(), userId, workspaceId);
    expect(doubles.execute).not.toHaveBeenCalled(); expect(doubles.poll).not.toHaveBeenCalled(); expect(doubles.add).not.toHaveBeenCalled();
    const write = fixture.writes.find(item => item.table === 'attempts' && item.kind === 'update')!;
    expect(write.data).toMatchObject({ status: 'failed', leaseUntil: null }); expect(write.data).not.toHaveProperty('text'); expect(write.data).not.toHaveProperty('providerJobId');
    expect(fixture.writes.find(item => item.table === 'run_events')?.data?.data).toMatchObject({ code: 'EXECUTION_SCOPE_REVOKED', upstreamCancelled: false });
  });
  it('厂商429自动重试前重新检查资格，拒绝创建新Attempt和Outbox', async () => {
    const a = attempt({ status: 'running', startedAt: new Date() }), fixture = engine([[a], [run], [run], [a]]);
    expect(await fixture.engine.rateLimitRetry(a, new AppError(429, '限流', 'PROVIDER_429'))).toBe('revoked');
    expect(fixture.writes.some(item => item.kind === 'insert' && ['attempts', 'outbox_events'].includes(item.table))).toBe(false);
    expect(fixture.writes.find(item => item.table === 'attempts')?.data?.status).toBe('submitting_unknown');
  });
  it('已知上游任务恢复前拒绝撤权账号；不遗失上游ID也不查询厂商', async () => {
    const a = attempt({ status: 'submitted', startedAt: new Date(), providerJobId: 'upstream-retained' }), fixture = engine([[run], [a]]);
    await fixture.engine.poll({} as ExecutionContext, a);
    expect(doubles.poll).not.toHaveBeenCalled(); expect(doubles.fetch).not.toHaveBeenCalled();
    expect(fixture.writes.some(item => item.table === 'outbox_events')).toBe(false);
    expect(fixture.writes.find(item => item.table === 'attempts')?.data).not.toHaveProperty('providerJobId');
  });
  it('取消命令同样不能在撤权后携带凭据发往厂商', async () => {
    const a = attempt({ status: 'cancel_requested', startedAt: new Date(), providerJobId: 'upstream-retained' }), fixture = engine([[a], [run], [a]]);
    await fixture.engine.cancelSubmitted(a.id);
    expect(doubles.fetch).not.toHaveBeenCalled();
    expect(fixture.writes.find(item => item.table === 'attempts')?.data?.status).toBe('submitting_unknown');
  });
  it('重新安排轮询会重新检查资格，不把撤权终态复活成submitted', async () => {
    const a = attempt({ status: 'submitted', providerJobId: 'upstream-retained', startedAt: new Date() }), fixture = engine([[a], [run], [a]]);
    await fixture.engine.schedulePoll(a, 1000);
    expect(fixture.writes.some(item => item.table === 'outbox_events')).toBe(false);
    expect(fixture.writes.filter(item => item.table === 'attempts').map(item => item.data?.status)).toEqual(['submitting_unknown']);
    const terminal = engine([[attempt({ status: 'submitting_unknown' })]]);
    doubles.access.mockClear(); await terminal.engine.schedulePoll(a, 1000);
    expect(terminal.writes).toHaveLength(0); expect(doubles.access).not.toHaveBeenCalled();
  });
  it('资格合法的旧空间仍沿用正常调度，不要求tenantId非空', async () => {
    doubles.access.mockResolvedValue({ tenantId: null, legacyUnassigned: true, workspaceId });
    const a = attempt({ status: 'submitted', providerJobId: 'legacy-job' }), fixture = engine([[a], [run]]);
    await fixture.engine.schedulePoll(a, 1000);
    expect(fixture.writes.find(item => item.table === 'outbox_events')?.data).toMatchObject({ attemptId, workspaceId, kind: 'poll' });
    expect(fixture.writes.find(item => item.table === 'attempts')?.data?.status).toBe('submitted');
  });
  it('数据库不可用不能被伪装为撤权或允许继续执行', async () => {
    doubles.access.mockRejectedValue(new Error('database-unavailable'));
    const a = attempt({ status: 'submitted' }), fixture = engine([[a], [run]]);
    await expect(fixture.engine.schedulePoll(a, 1000)).rejects.toThrow('database-unavailable');
    expect(fixture.writes).toHaveLength(0); expect(doubles.execute).not.toHaveBeenCalled();
  });
  it('Outbox投递前复核资格，撤权任务不进入Redis且旧投递记录被明确消费', async () => {
    const a = attempt(), outbox = { id: randomUUID(), workspaceId, attemptId, kind: 'execute' };
    const fixture = engine([[], [], [outbox], [a], [run], [a], []]);
    await fixture.engine.tick();
    expect(doubles.add).not.toHaveBeenCalled();
    expect(fixture.writes.find(item => item.table === 'outbox_events' && item.kind === 'update')?.data?.deliveredAt).toBeInstanceOf(Date);
    expect(fixture.writes.find(item => item.table === 'attempts')?.data?.status).toBe('failed');
    expect(fixture.remaining()).toBe(0);
  });
  it('Redis丢失后的任务恢复不重新排入已撤权账号的已知上游查单', async () => {
    const a = attempt({ status: 'submitted', providerJobId: 'preserved-task', startedAt: new Date() });
    const fixture = engine([[], [], [], [a], [run], [a]]);
    await fixture.engine.tick();
    expect(doubles.add).not.toHaveBeenCalled();
    expect(fixture.writes.some(item => item.table === 'outbox_events' && item.kind === 'insert')).toBe(false);
    expect(fixture.writes.find(item => item.table === 'attempts')?.data?.status).toBe('submitting_unknown');
    expect(fixture.remaining()).toBe(0);
  });
});
