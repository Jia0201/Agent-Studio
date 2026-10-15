import { describe, expect, it } from 'vitest';
import {
  AgentControlPlane,
  AgentControlPlaneError,
  InMemoryAgentControlPlaneRepository,
} from '../../packages/domain/agent-control-plane';

const id = (suffix: string) => `10000000-0000-4000-8000-${suffix.padStart(12, '0')}`;

function setup(notify?: (runId: string, sequence: string) => Promise<void>) {
  let nextId = 100;
  const repository = new InMemoryAgentControlPlaneRepository();
  const controlPlane = new AgentControlPlane(repository, {
    idFactory: () => id(String(nextId++)),
    now: () => new Date('2026-09-22T10:00:00.000Z'),
    notify,
  });
  return { controlPlane, repository };
}

describe('Agent 控制面合同', () => {
  it('草稿使用 revision CAS，compile 生成不可变且可幂等复用的版本', async () => {
    const { controlPlane, repository } = setup();
    const application = await controlPlane.createApplication({
      workspaceId: id('1'),
      ownerUserId: id('2'),
      name: '订单助手',
      goal: '处理订单',
      definition: { members: [{ key: 'order', role: 'assistant' }] },
    });

    const updated = await controlPlane.updateDraft({
      applicationId: application.id,
      workspaceId: id('1'),
      ownerUserId: id('2'),
      expectedRevision: 1,
      definition: { members: [{ key: 'order', role: 'assistant', prompt: 'v2' }] },
    });
    expect(updated.revision).toBe(2);

    await expect(controlPlane.updateDraft({
      applicationId: application.id,
      workspaceId: id('1'),
      ownerUserId: id('2'),
      expectedRevision: 1,
      definition: { members: [] },
    })).rejects.toMatchObject<Partial<AgentControlPlaneError>>({ code: 'REVISION_CONFLICT' });

    const compiled = await controlPlane.compileApplication({
      applicationId: application.id,
      workspaceId: id('1'),
      ownerUserId: id('2'),
      expectedDraftRevision: 2,
      compilerVersion: 'agent-compiler/0.1.0',
    });
    const replay = await controlPlane.compileApplication({
      applicationId: application.id,
      workspaceId: id('1'),
      ownerUserId: id('2'),
      expectedDraftRevision: 2,
      compilerVersion: 'agent-compiler/0.1.0',
    });

    expect(replay.id).toBe(compiled.id);
    expect(compiled.sourceDraftRevision).toBe(2);
    expect(repository.inspect().versions).toHaveLength(1);
    expect(Object.isFrozen(compiled.definition)).toBe(true);
  });

  it('创建 Run 与 outbox 原子提交，同幂等请求复用且同 session 冲突', async () => {
    const { controlPlane, repository } = setup();
    const session = await controlPlane.createSession({
      id: id('20'), workspaceId: id('1'), ownerUserId: id('2'), applicationId: id('3'), businessSessionId: id('4'),
    });
    const input = {
      workspaceId: id('1'), ownerUserId: id('2'), sessionId: session.id,
      applicationVersionId: id('5'), executionIdentityId: id('6'),
      idempotencyKey: 'submit-1', requestHash: 'a'.repeat(64), snapshot: { prompt: 'hello' },
      expectedRuntimeDigest: `sha256:${'b'.repeat(64)}`,
    };

    const [first, replay] = await Promise.all([
      controlPlane.createRun(input),
      controlPlane.createRun(input),
    ]);
    expect(replay.id).toBe(first.id);
    expect(repository.inspect().runs).toHaveLength(1);
    expect(repository.inspect().outbox).toHaveLength(1);
    expect(repository.inspect().sessions[0]?.activeRunId).toBe(first.id);

    await expect(controlPlane.createRun({ ...input, idempotencyKey: 'submit-2', requestHash: 'c'.repeat(64) }))
      .rejects.toMatchObject<Partial<AgentControlPlaneError>>({ code: 'SESSION_BUSY' });
    await expect(controlPlane.createRun({ ...input, requestHash: 'd'.repeat(64) }))
      .rejects.toMatchObject<Partial<AgentControlPlaneError>>({ code: 'IDEMPOTENCY_CONFLICT' });
  });

  it('claim 固定 dispatch identity 并递增 epoch，旧 epoch 与异摘要执行登记被拒绝', async () => {
    const { controlPlane } = setup();
    const session = await controlPlane.createSession({
      id: id('20'), workspaceId: id('1'), ownerUserId: id('2'), applicationId: id('3'), businessSessionId: id('4'),
    });
    const run = await controlPlane.createRun({
      workspaceId: id('1'), ownerUserId: id('2'), sessionId: session.id,
      applicationVersionId: id('5'), executionIdentityId: id('6'), idempotencyKey: 'submit-1',
      requestHash: 'a'.repeat(64), snapshot: { prompt: 'hello' }, expectedRuntimeDigest: `sha256:${'b'.repeat(64)}`,
    });

    const claimed = await controlPlane.claimRun({ runId: run.id, dispatchRevision: 1, runtimeId: 'runtime-a', leaseMs: 30_000 });
    expect(claimed.leaseEpoch).toBe(1n);
    expect(claimed.runtimeExecutionKey).toBe(`${run.id}:1`);
    const execution = await controlPlane.registerRuntimeExecution({
      runId: run.id, dispatchRevision: 1, leaseEpoch: 1n, runtimeId: 'runtime-a',
      runtimeExecutionKey: `${run.id}:1`, requestHash: run.snapshotHash,
    });
    expect((await controlPlane.registerRuntimeExecution({
      runId: run.id, dispatchRevision: 1, leaseEpoch: 1n, runtimeId: 'runtime-a',
      runtimeExecutionKey: `${run.id}:1`, requestHash: run.snapshotHash,
    })).id).toBe(execution.id);

    await expect(controlPlane.heartbeat({ runId: run.id, runtimeId: 'runtime-a', leaseEpoch: 0n, leaseMs: 30_000 }))
      .rejects.toMatchObject<Partial<AgentControlPlaneError>>({ code: 'STALE_EPOCH' });
    await expect(controlPlane.registerRuntimeExecution({
      runId: run.id, dispatchRevision: 1, leaseEpoch: 1n, runtimeId: 'runtime-a',
      runtimeExecutionKey: `${run.id}:1`, requestHash: 'c'.repeat(64),
    })).rejects.toMatchObject<Partial<AgentControlPlaneError>>({ code: 'EXECUTION_CONFLICT' });
  });

  it('取消只记录 cancel_requested，不冒充 Runtime 已完成取消', async () => {
    const { controlPlane } = setup();
    const session = await controlPlane.createSession({ id: id('20'), workspaceId: id('1'), ownerUserId: id('2'), applicationId: id('3'), businessSessionId: id('4') });
    const run = await controlPlane.createRun({
      workspaceId: id('1'), ownerUserId: id('2'), sessionId: session.id, applicationVersionId: id('5'), executionIdentityId: id('6'),
      idempotencyKey: 'cancel-me', requestHash: 'a'.repeat(64), snapshot: {}, expectedRuntimeDigest: `sha256:${'b'.repeat(64)}`,
    });

    const cancelled = await controlPlane.requestCancellation({ runId: run.id, workspaceId: id('1'), ownerUserId: id('2') });
    expect(cancelled.status).toBe('cancel_requested');
    expect(cancelled.status).not.toBe('cancelled');
  });

  it('事件批次连续编号、按 payloadHash 去重、终态 fencing，通知失败不回滚事实', async () => {
    const { controlPlane, repository } = setup(async () => { throw new Error('redis unavailable'); });
    const session = await controlPlane.createSession({ id: id('20'), workspaceId: id('1'), ownerUserId: id('2'), applicationId: id('3'), businessSessionId: id('4') });
    const run = await controlPlane.createRun({
      workspaceId: id('1'), ownerUserId: id('2'), sessionId: session.id, applicationVersionId: id('5'), executionIdentityId: id('6'),
      idempotencyKey: 'events', requestHash: 'a'.repeat(64), snapshot: {}, expectedRuntimeDigest: `sha256:${'b'.repeat(64)}`,
    });
    await controlPlane.claimRun({ runId: run.id, dispatchRevision: 1, runtimeId: 'runtime-a', leaseMs: 30_000 });
    const events = [
      { sourceId: 'runtime-a', sourceEventId: 'event-1', sourceSeq: '1', eventType: 'run.started', payload: { phase: 'start' } },
      { sourceId: 'runtime-a', sourceEventId: 'event-2', sourceSeq: '2', eventType: 'run.succeeded', payload: { result: 'ok' } },
    ] as const;

    const accepted = await controlPlane.appendEventBatch({ runId: run.id, runtimeId: 'runtime-a', leaseEpoch: 1n, events });
    expect(accepted).toEqual({ accepted: 2, duplicates: 0, lastCommittedSequence: '2', notificationDelivered: false });
    expect(repository.inspect().events.map(event => event.eventSequence)).toEqual([1n, 2n]);
    expect(repository.inspect().runs[0]?.status).toBe('succeeded');
    expect(repository.inspect().sessions[0]?.activeRunId).toBeNull();

    const replay = await controlPlane.appendEventBatch({ runId: run.id, runtimeId: 'runtime-a', leaseEpoch: 1n, events });
    expect(replay).toMatchObject({ accepted: 0, duplicates: 2, lastCommittedSequence: '2' });
    await expect(controlPlane.appendEventBatch({
      runId: run.id, runtimeId: 'runtime-a', leaseEpoch: 1n,
      events: [
        { sourceId: 'runtime-a', sourceEventId: 'will-rollback', sourceSeq: '3', eventType: 'run.started', payload: {} },
        { ...events[0], payload: { phase: 'different' } },
      ],
    })).rejects.toMatchObject<Partial<AgentControlPlaneError>>({ code: 'EVENT_CONFLICT' });
    expect(repository.inspect().events).toHaveLength(2);

    await controlPlane.appendEventBatch({
      runId: run.id, runtimeId: 'runtime-a', leaseEpoch: 1n,
      events: [{ sourceId: 'runtime-a', sourceEventId: 'event-3', sourceSeq: '3', eventType: 'run.started', payload: {} }],
    });
    expect(repository.inspect().runs[0]?.status).toBe('succeeded');
    expect(repository.inspect().events.at(-1)?.eventSequence).toBe(3n);
  });

  it('操作账本同键异摘要冲突，unknown 不会被自动准备或再次提交', async () => {
    const { controlPlane } = setup();
    const session = await controlPlane.createSession({ id: id('20'), workspaceId: id('1'), ownerUserId: id('2'), applicationId: id('3'), businessSessionId: id('4') });
    const run = await controlPlane.createRun({
      workspaceId: id('1'), ownerUserId: id('2'), sessionId: session.id, applicationVersionId: id('5'), executionIdentityId: id('6'),
      idempotencyKey: 'operations', requestHash: 'a'.repeat(64), snapshot: {}, expectedRuntimeDigest: `sha256:${'b'.repeat(64)}`,
    });

    const prepared = await controlPlane.prepareOperation({
      runId: run.id, operationId: 'tool:write:1', operationType: 'write', requestHash: 'c'.repeat(64),
    });
    expect(prepared.shouldExecute).toBe(true);
    await controlPlane.transitionOperation({ runId: run.id, operationId: 'tool:write:1', status: 'submitted', upstreamRequestId: 'upstream-1' });
    await controlPlane.transitionOperation({ runId: run.id, operationId: 'tool:write:1', status: 'unknown', lastError: 'timeout after submit' });

    const replay = await controlPlane.prepareOperation({
      runId: run.id, operationId: 'tool:write:1', operationType: 'write', requestHash: 'c'.repeat(64),
    });
    expect(replay.record.status).toBe('unknown');
    expect(replay.shouldExecute).toBe(false);
    await expect(controlPlane.transitionOperation({ runId: run.id, operationId: 'tool:write:1', status: 'submitted' }))
      .rejects.toMatchObject<Partial<AgentControlPlaneError>>({ code: 'INVALID_TRANSITION' });
    await expect(controlPlane.prepareOperation({
      runId: run.id, operationId: 'tool:write:1', operationType: 'write', requestHash: 'd'.repeat(64),
    })).rejects.toMatchObject<Partial<AgentControlPlaneError>>({ code: 'OPERATION_CONFLICT' });
  });
});
