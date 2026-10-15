import { createHash } from 'node:crypto';

export const AGENT_CONTROL_PLANE_CONTRACT_VERSION = 'agent-contract/0.1.0' as const;

export type JsonValue = null | boolean | number | string | JsonValue[] | { [key: string]: JsonValue };

export class AgentControlPlaneError extends Error {
  constructor(
    public readonly code:
      | 'NOT_FOUND'
      | 'SCOPE_MISMATCH'
      | 'REVISION_CONFLICT'
      | 'IDEMPOTENCY_CONFLICT'
      | 'SESSION_BUSY'
      | 'STALE_EPOCH'
      | 'EXECUTION_CONFLICT'
      | 'EVENT_CONFLICT'
      | 'TERMINAL_CONFLICT'
      | 'OPERATION_CONFLICT'
      | 'INVALID_TRANSITION',
    message: string,
  ) {
    super(message);
    this.name = 'AgentControlPlaneError';
  }
}

type Application = {
  id: string;
  workspaceId: string;
  ownerUserId: string;
  name: string;
  goal: string;
  currentDraftRevision: number;
};

export type AgentApplicationDraft = {
  applicationId: string;
  workspaceId: string;
  ownerUserId: string;
  revision: number;
  schemaVersion: typeof AGENT_CONTROL_PLANE_CONTRACT_VERSION;
  definition: JsonValue;
  definitionHash: string;
};

export type AgentApplicationVersion = {
  id: string;
  applicationId: string;
  workspaceId: string;
  ownerUserId: string;
  version: number;
  sourceDraftRevision: number;
  schemaVersion: typeof AGENT_CONTROL_PLANE_CONTRACT_VERSION;
  definition: JsonValue;
  contentHash: string;
  compilerVersion: string;
};

export type AgentSession = {
  id: string;
  workspaceId: string;
  ownerUserId: string;
  applicationId: string;
  businessSessionId: string;
  activeRunId: string | null;
  revision: number;
  status: 'active' | 'archived';
};

export type AgentRunStatus = 'queued' | 'dispatching' | 'running' | 'waiting_input' | 'waiting_tool_confirmation' | 'cancel_requested' | 'succeeded' | 'failed' | 'cancelled' | 'timed_out' | 'unknown';

export type AgentRun = {
  id: string;
  workspaceId: string;
  ownerUserId: string;
  sessionId: string;
  applicationVersionId: string;
  executionIdentityId: string;
  snapshot: JsonValue;
  snapshotHash: string;
  idempotencyKey: string;
  requestHash: string;
  status: AgentRunStatus;
  nextEventSequence: bigint;
  dispatchRevision: number;
  leaseEpoch: bigint;
  leaseHolder: string | null;
  leaseUntil: Date | null;
  expectedRuntimeDigest: string;
  actualRuntimeDigest: string | null;
};

export type AgentOutboxRecord = {
  id: string;
  workspaceId: string;
  ownerUserId: string;
  runId: string;
  kind: 'agent.run.queued';
  payload: { runId: string; dispatchRevision: number };
  availableAt: Date;
  deliveredAt: Date | null;
  retryCount: number;
};

export type AgentRuntimeExecution = {
  id: string;
  workspaceId: string;
  ownerUserId: string;
  runId: string;
  dispatchRevision: number;
  runtimeExecutionKey: string;
  leaseEpoch: bigint;
  runtimeId: string;
  requestHash: string;
  status: 'registered' | 'running' | 'finished' | 'lost' | 'reconciled';
};

export type AgentEventRecord = {
  id: string;
  workspaceId: string;
  ownerUserId: string;
  runId: string;
  eventSequence: bigint;
  sourceId: string;
  sourceEventId: string;
  sourceSequence: bigint;
  eventType: string;
  payload: { [key: string]: JsonValue };
  payloadHash: string;
};

export type AgentOperationStatus = 'prepared' | 'submitted' | 'succeeded' | 'failed' | 'unknown';
export type AgentOperationRecord = {
  id: string;
  workspaceId: string;
  ownerUserId: string;
  runId: string;
  operationId: string;
  operationType: string;
  requestHash: string;
  status: AgentOperationStatus;
  upstreamRequestId: string | null;
  resultRef: string | null;
  lastError: string | null;
};

type RepositoryState = {
  applications: Map<string, Application>;
  drafts: Map<string, AgentApplicationDraft>;
  versions: Map<string, AgentApplicationVersion>;
  sessions: Map<string, AgentSession>;
  runs: Map<string, AgentRun>;
  outbox: Map<string, AgentOutboxRecord>;
  executions: Map<string, AgentRuntimeExecution>;
  events: Map<string, AgentEventRecord>;
  operations: Map<string, AgentOperationRecord>;
};

export type AgentControlPlaneTransaction = RepositoryState;

export interface AgentControlPlaneRepository {
  transaction<T>(work: (tx: AgentControlPlaneTransaction) => T | Promise<T>): Promise<T>;
}

function cloneState(state: RepositoryState): RepositoryState {
  return structuredClone(state);
}

export class InMemoryAgentControlPlaneRepository implements AgentControlPlaneRepository {
  private state: RepositoryState = {
    applications: new Map(),
    drafts: new Map(),
    versions: new Map(),
    sessions: new Map(),
    runs: new Map(),
    outbox: new Map(),
    executions: new Map(),
    events: new Map(),
    operations: new Map(),
  };
  private tail: Promise<void> = Promise.resolve();

  async transaction<T>(work: (tx: AgentControlPlaneTransaction) => T | Promise<T>): Promise<T> {
    const previous = this.tail;
    let release!: () => void;
    this.tail = new Promise<void>(resolve => { release = resolve; });
    await previous;
    const candidate = cloneState(this.state);
    try {
      const result = await work(candidate);
      this.state = candidate;
      return result;
    } finally {
      release();
    }
  }

  inspect() {
    const state = cloneState(this.state);
    return {
      applications: [...state.applications.values()],
      drafts: [...state.drafts.values()],
      versions: [...state.versions.values()],
      sessions: [...state.sessions.values()],
      runs: [...state.runs.values()],
      outbox: [...state.outbox.values()],
      executions: [...state.executions.values()],
      events: [...state.events.values()],
      operations: [...state.operations.values()],
    };
  }
}

type ControlPlaneDependencies = {
  idFactory: () => string;
  now: () => Date;
  notify?: (runId: string, sequence: string) => Promise<void>;
};

function canonicalJson(value: JsonValue): string {
  if (value === null || typeof value !== 'object') return JSON.stringify(value);
  if (Array.isArray(value)) return `[${value.map(canonicalJson).join(',')}]`;
  return `{${Object.keys(value).sort().map(key => `${JSON.stringify(key)}:${canonicalJson(value[key]!)}`).join(',')}}`;
}

function contentHash(value: JsonValue): string {
  return createHash('sha256').update(canonicalJson(value)).digest('hex');
}

function frozenCopy<T extends JsonValue>(value: T): T {
  const copy = structuredClone(value);
  const freeze = (item: JsonValue): void => {
    if (!item || typeof item !== 'object') return;
    Object.freeze(item);
    Object.values(item).forEach(child => freeze(child));
  };
  freeze(copy);
  return copy;
}

function assertScope(row: { workspaceId: string; ownerUserId: string } | undefined, workspaceId: string, ownerUserId: string): asserts row {
  if (!row) throw new AgentControlPlaneError('NOT_FOUND', 'Agent 对象不存在');
  if (row.workspaceId !== workspaceId || row.ownerUserId !== ownerUserId) {
    throw new AgentControlPlaneError('SCOPE_MISMATCH', 'Agent 对象不属于当前归属范围');
  }
}

const terminalStatuses: ReadonlySet<AgentRunStatus> = new Set(['succeeded', 'failed', 'cancelled', 'timed_out', 'unknown']);
function isTerminal(status: AgentRunStatus): boolean {
  return terminalStatuses.has(status);
}

export class AgentControlPlane {
  constructor(
    private readonly repository: AgentControlPlaneRepository,
    private readonly dependencies: ControlPlaneDependencies,
  ) {}

  async createSession(input: {
    id?: string;
    workspaceId: string;
    ownerUserId: string;
    applicationId: string;
    businessSessionId: string;
  }): Promise<AgentSession> {
    return this.repository.transaction(tx => {
      const existing = [...tx.sessions.values()].find(session =>
        session.workspaceId === input.workspaceId
        && session.ownerUserId === input.ownerUserId
        && session.businessSessionId === input.businessSessionId,
      );
      if (existing) return structuredClone(existing);
      const session: AgentSession = {
        id: input.id ?? this.dependencies.idFactory(),
        workspaceId: input.workspaceId,
        ownerUserId: input.ownerUserId,
        applicationId: input.applicationId,
        businessSessionId: input.businessSessionId,
        activeRunId: null,
        revision: 1,
        status: 'active',
      };
      tx.sessions.set(session.id, session);
      return structuredClone(session);
    });
  }

  async createRun(input: {
    workspaceId: string;
    ownerUserId: string;
    sessionId: string;
    applicationVersionId: string;
    executionIdentityId: string;
    idempotencyKey: string;
    requestHash: string;
    snapshot: JsonValue;
    expectedRuntimeDigest: string;
  }): Promise<AgentRun> {
    return this.repository.transaction(tx => {
      const session = tx.sessions.get(input.sessionId);
      assertScope(session, input.workspaceId, input.ownerUserId);
      const replay = [...tx.runs.values()].find(run =>
        run.workspaceId === input.workspaceId
        && run.ownerUserId === input.ownerUserId
        && run.sessionId === input.sessionId
        && run.idempotencyKey === input.idempotencyKey,
      );
      if (replay) {
        if (replay.requestHash !== input.requestHash) {
          throw new AgentControlPlaneError('IDEMPOTENCY_CONFLICT', '相同 Run 幂等键对应不同请求摘要');
        }
        return structuredClone(replay);
      }
      if (session.activeRunId) throw new AgentControlPlaneError('SESSION_BUSY', '当前 Agent 会话已有活跃根 Run');
      const snapshot = frozenCopy(input.snapshot);
      const run: AgentRun = {
        id: this.dependencies.idFactory(),
        workspaceId: input.workspaceId,
        ownerUserId: input.ownerUserId,
        sessionId: input.sessionId,
        applicationVersionId: input.applicationVersionId,
        executionIdentityId: input.executionIdentityId,
        snapshot,
        snapshotHash: contentHash(snapshot),
        idempotencyKey: input.idempotencyKey,
        requestHash: input.requestHash,
        status: 'queued',
        nextEventSequence: 1n,
        dispatchRevision: 1,
        leaseEpoch: 0n,
        leaseHolder: null,
        leaseUntil: null,
        expectedRuntimeDigest: input.expectedRuntimeDigest,
        actualRuntimeDigest: null,
      };
      const outbox: AgentOutboxRecord = {
        id: this.dependencies.idFactory(),
        workspaceId: run.workspaceId,
        ownerUserId: run.ownerUserId,
        runId: run.id,
        kind: 'agent.run.queued',
        payload: { runId: run.id, dispatchRevision: run.dispatchRevision },
        availableAt: this.dependencies.now(),
        deliveredAt: null,
        retryCount: 0,
      };
      tx.runs.set(run.id, run);
      tx.outbox.set(outbox.id, outbox);
      session.activeRunId = run.id;
      session.revision += 1;
      return structuredClone(run);
    });
  }

  async claimRun(input: {
    runId: string;
    dispatchRevision: number;
    runtimeId: string;
    leaseMs: number;
  }): Promise<AgentRun & { runtimeExecutionKey: string }> {
    return this.repository.transaction(tx => {
      const run = tx.runs.get(input.runId);
      if (!run) throw new AgentControlPlaneError('NOT_FOUND', 'Run 不存在');
      if (run.dispatchRevision !== input.dispatchRevision) {
        throw new AgentControlPlaneError('EXECUTION_CONFLICT', 'dispatch revision 已变化');
      }
      if (run.status !== 'queued') throw new AgentControlPlaneError('INVALID_TRANSITION', '当前 Run 不可领取');
      run.status = 'dispatching';
      run.leaseEpoch += 1n;
      run.leaseHolder = input.runtimeId;
      run.leaseUntil = new Date(this.dependencies.now().getTime() + input.leaseMs);
      return { ...structuredClone(run), runtimeExecutionKey: `${run.id}:${run.dispatchRevision}` };
    });
  }

  async registerRuntimeExecution(input: {
    runId: string;
    dispatchRevision: number;
    leaseEpoch: bigint;
    runtimeId: string;
    runtimeExecutionKey: string;
    requestHash: string;
  }): Promise<AgentRuntimeExecution> {
    return this.repository.transaction(tx => {
      const run = tx.runs.get(input.runId);
      if (!run) throw new AgentControlPlaneError('NOT_FOUND', 'Run 不存在');
      this.assertCurrentLease(run, input.runtimeId, input.leaseEpoch);
      const existing = [...tx.executions.values()].find(execution =>
        execution.runId === input.runId && execution.dispatchRevision === input.dispatchRevision,
      );
      if (existing) {
        if (existing.runtimeExecutionKey !== input.runtimeExecutionKey || existing.requestHash !== input.requestHash
          || existing.leaseEpoch !== input.leaseEpoch || existing.runtimeId !== input.runtimeId) {
          throw new AgentControlPlaneError('EXECUTION_CONFLICT', '同一 dispatch revision 对应不同 Runtime 执行请求');
        }
        return structuredClone(existing);
      }
      if (input.dispatchRevision !== run.dispatchRevision || input.runtimeExecutionKey !== `${run.id}:${run.dispatchRevision}`) {
        throw new AgentControlPlaneError('EXECUTION_CONFLICT', 'Runtime execution identity 与当前 dispatch 不一致');
      }
      const execution: AgentRuntimeExecution = {
        id: this.dependencies.idFactory(),
        workspaceId: run.workspaceId,
        ownerUserId: run.ownerUserId,
        runId: run.id,
        dispatchRevision: run.dispatchRevision,
        runtimeExecutionKey: input.runtimeExecutionKey,
        leaseEpoch: input.leaseEpoch,
        runtimeId: input.runtimeId,
        requestHash: input.requestHash,
        status: 'registered',
      };
      tx.executions.set(execution.id, execution);
      return structuredClone(execution);
    });
  }

  async heartbeat(input: { runId: string; runtimeId: string; leaseEpoch: bigint; leaseMs: number }): Promise<AgentRun> {
    return this.repository.transaction(tx => {
      const run = tx.runs.get(input.runId);
      if (!run) throw new AgentControlPlaneError('NOT_FOUND', 'Run 不存在');
      this.assertCurrentLease(run, input.runtimeId, input.leaseEpoch);
      run.leaseUntil = new Date(this.dependencies.now().getTime() + input.leaseMs);
      return structuredClone(run);
    });
  }

  async requestCancellation(input: { runId: string; workspaceId: string; ownerUserId: string }): Promise<AgentRun> {
    return this.repository.transaction(tx => {
      const run = tx.runs.get(input.runId);
      assertScope(run, input.workspaceId, input.ownerUserId);
      if (isTerminal(run.status)) return structuredClone(run);
      run.status = 'cancel_requested';
      return structuredClone(run);
    });
  }

  async appendEventBatch(input: {
    runId: string;
    runtimeId: string;
    leaseEpoch: bigint;
    events: readonly {
      sourceId: string;
      sourceEventId: string;
      sourceSeq: string;
      eventType: string;
      payload: { [key: string]: JsonValue };
    }[];
  }): Promise<{ accepted: number; duplicates: number; lastCommittedSequence: string; notificationDelivered: boolean }> {
    const committed = await this.repository.transaction(tx => {
      const run = tx.runs.get(input.runId);
      if (!run) throw new AgentControlPlaneError('NOT_FOUND', 'Run 不存在');
      this.assertCurrentLease(run, input.runtimeId, input.leaseEpoch);
      let accepted = 0;
      let duplicates = 0;
      for (const event of input.events) {
        const key = `${event.sourceId}\u0000${run.id}\u0000${event.sourceEventId}`;
        const hash = contentHash(event.payload);
        const existing = tx.events.get(key);
        if (existing) {
          if (existing.payloadHash !== hash || existing.eventType !== event.eventType || existing.sourceSequence !== BigInt(event.sourceSeq)) {
            throw new AgentControlPlaneError('EVENT_CONFLICT', '重复 source event 对应不同内容');
          }
          duplicates += 1;
          continue;
        }
        const record: AgentEventRecord = {
          id: this.dependencies.idFactory(),
          workspaceId: run.workspaceId,
          ownerUserId: run.ownerUserId,
          runId: run.id,
          eventSequence: run.nextEventSequence,
          sourceId: event.sourceId,
          sourceEventId: event.sourceEventId,
          sourceSequence: BigInt(event.sourceSeq),
          eventType: event.eventType,
          payload: frozenCopy(event.payload),
          payloadHash: hash,
        };
        tx.events.set(key, record);
        run.nextEventSequence += 1n;
        accepted += 1;
        this.projectRunEvent(tx, run, event.eventType);
      }
      return {
        accepted,
        duplicates,
        lastCommittedSequence: (run.nextEventSequence - 1n).toString(),
      };
    });

    let notificationDelivered = true;
    if (committed.accepted > 0 && this.dependencies.notify) {
      try {
        await this.dependencies.notify(input.runId, committed.lastCommittedSequence);
      } catch {
        notificationDelivered = false;
      }
    }
    return { ...committed, notificationDelivered };
  }

  async prepareOperation(input: {
    runId: string;
    operationId: string;
    operationType: string;
    requestHash: string;
  }): Promise<{ record: AgentOperationRecord; shouldExecute: boolean }> {
    return this.repository.transaction(tx => {
      const run = tx.runs.get(input.runId);
      if (!run) throw new AgentControlPlaneError('NOT_FOUND', 'Run 不存在');
      const key = `${run.id}\u0000${input.operationId}`;
      const existing = tx.operations.get(key);
      if (existing) {
        if (existing.requestHash !== input.requestHash || existing.operationType !== input.operationType) {
          throw new AgentControlPlaneError('OPERATION_CONFLICT', '相同 operation id 对应不同请求摘要或类型');
        }
        return { record: structuredClone(existing), shouldExecute: false };
      }
      const record: AgentOperationRecord = {
        id: this.dependencies.idFactory(),
        workspaceId: run.workspaceId,
        ownerUserId: run.ownerUserId,
        runId: run.id,
        operationId: input.operationId,
        operationType: input.operationType,
        requestHash: input.requestHash,
        status: 'prepared',
        upstreamRequestId: null,
        resultRef: null,
        lastError: null,
      };
      tx.operations.set(key, record);
      return { record: structuredClone(record), shouldExecute: true };
    });
  }

  async transitionOperation(input: {
    runId: string;
    operationId: string;
    status: AgentOperationStatus;
    upstreamRequestId?: string;
    resultRef?: string;
    lastError?: string;
  }): Promise<AgentOperationRecord> {
    return this.repository.transaction(tx => {
      const record = tx.operations.get(`${input.runId}\u0000${input.operationId}`);
      if (!record) throw new AgentControlPlaneError('NOT_FOUND', '操作账本记录不存在');
      const allowed: Readonly<Record<AgentOperationStatus, readonly AgentOperationStatus[]>> = {
        prepared: ['submitted', 'failed', 'unknown'],
        submitted: ['succeeded', 'failed', 'unknown'],
        succeeded: [],
        failed: [],
        unknown: [],
      };
      if (input.status !== record.status && !allowed[record.status].includes(input.status)) {
        throw new AgentControlPlaneError('INVALID_TRANSITION', `操作账本不能从 ${record.status} 进入 ${input.status}`);
      }
      record.status = input.status;
      if (input.upstreamRequestId !== undefined) record.upstreamRequestId = input.upstreamRequestId;
      if (input.resultRef !== undefined) record.resultRef = input.resultRef;
      if (input.lastError !== undefined) record.lastError = input.lastError;
      return structuredClone(record);
    });
  }

  private assertCurrentLease(run: AgentRun, runtimeId: string, leaseEpoch: bigint): void {
    if (run.leaseEpoch !== leaseEpoch || run.leaseHolder !== runtimeId) {
      throw new AgentControlPlaneError('STALE_EPOCH', 'Runtime lease epoch 已过期');
    }
  }

  private projectRunEvent(tx: AgentControlPlaneTransaction, run: AgentRun, eventType: string): void {
    if (isTerminal(run.status)) return;
    const statusByEvent: Readonly<Record<string, AgentRunStatus>> = {
      'run.started': 'running',
      'run.cancel_requested': 'cancel_requested',
      'run.succeeded': 'succeeded',
      'run.failed': 'failed',
      'run.cancelled': 'cancelled',
      'run.timed_out': 'timed_out',
      'run.unknown': 'unknown',
    };
    const next = statusByEvent[eventType];
    if (!next) return;
    run.status = next;
    if (isTerminal(next)) {
      const session = tx.sessions.get(run.sessionId);
      if (session?.activeRunId === run.id) {
        session.activeRunId = null;
        session.revision += 1;
      }
    }
  }

  async createApplication(input: {
    workspaceId: string;
    ownerUserId: string;
    name: string;
    goal: string;
    definition: JsonValue;
  }): Promise<Application> {
    return this.repository.transaction(tx => {
      const application: Application = {
        id: this.dependencies.idFactory(),
        workspaceId: input.workspaceId,
        ownerUserId: input.ownerUserId,
        name: input.name,
        goal: input.goal,
        currentDraftRevision: 1,
      };
      const definition = frozenCopy(input.definition);
      tx.applications.set(application.id, application);
      tx.drafts.set(application.id, {
        applicationId: application.id,
        workspaceId: input.workspaceId,
        ownerUserId: input.ownerUserId,
        revision: 1,
        schemaVersion: AGENT_CONTROL_PLANE_CONTRACT_VERSION,
        definition,
        definitionHash: contentHash(definition),
      });
      return structuredClone(application);
    });
  }

  async updateDraft(input: {
    applicationId: string;
    workspaceId: string;
    ownerUserId: string;
    expectedRevision: number;
    definition: JsonValue;
  }): Promise<AgentApplicationDraft> {
    return this.repository.transaction(tx => {
      const application = tx.applications.get(input.applicationId);
      const draft = tx.drafts.get(input.applicationId);
      assertScope(application, input.workspaceId, input.ownerUserId);
      assertScope(draft, input.workspaceId, input.ownerUserId);
      if (draft.revision !== input.expectedRevision) {
        throw new AgentControlPlaneError('REVISION_CONFLICT', '草稿已被其他请求修改');
      }
      const definition = frozenCopy(input.definition);
      const next: AgentApplicationDraft = {
        ...draft,
        revision: draft.revision + 1,
        definition,
        definitionHash: contentHash(definition),
      };
      application.currentDraftRevision = next.revision;
      tx.drafts.set(input.applicationId, next);
      return structuredClone(next);
    });
  }

  async compileApplication(input: {
    applicationId: string;
    workspaceId: string;
    ownerUserId: string;
    expectedDraftRevision: number;
    compilerVersion: string;
  }): Promise<AgentApplicationVersion> {
    return this.repository.transaction(tx => {
      const application = tx.applications.get(input.applicationId);
      const draft = tx.drafts.get(input.applicationId);
      assertScope(application, input.workspaceId, input.ownerUserId);
      assertScope(draft, input.workspaceId, input.ownerUserId);
      if (draft.revision !== input.expectedDraftRevision) {
        throw new AgentControlPlaneError('REVISION_CONFLICT', '编译所依据的草稿 revision 已变化');
      }
      const existing = [...tx.versions.values()].find(version =>
        version.applicationId === input.applicationId
        && version.contentHash === draft.definitionHash
        && version.compilerVersion === input.compilerVersion,
      );
      if (existing) return frozenCopy(existing as unknown as JsonValue) as unknown as AgentApplicationVersion;
      const version: AgentApplicationVersion = {
        id: this.dependencies.idFactory(),
        applicationId: application.id,
        workspaceId: application.workspaceId,
        ownerUserId: application.ownerUserId,
        version: [...tx.versions.values()].filter(item => item.applicationId === application.id).length + 1,
        sourceDraftRevision: draft.revision,
        schemaVersion: AGENT_CONTROL_PLANE_CONTRACT_VERSION,
        definition: frozenCopy(draft.definition),
        contentHash: draft.definitionHash,
        compilerVersion: input.compilerVersion,
      };
      tx.versions.set(version.id, version);
      return frozenCopy(version as unknown as JsonValue) as unknown as AgentApplicationVersion;
    });
  }
}
