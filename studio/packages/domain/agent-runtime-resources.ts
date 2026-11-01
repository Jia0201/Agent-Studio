import { randomUUID } from 'node:crypto';
import { and, desc, eq, inArray, isNull } from 'drizzle-orm';
import { z } from 'zod';
import * as t from '../database';
import type { AgentApplicationScope } from './agent-applications';
import { agentApplicationHash } from './agent-applications';
import { AppError, sha256 } from './security';
import type { Env } from './env';
import { safeFetch, limitedBody, validateUrl } from '../model-executor/network';
import { agentStateCompatibility } from './agent-state-compatibility';
import { frozenAgentSnapshotSchema } from '../contracts/agent/executions';

export const skillManifestSchema = z.object({
  name: z.string().regex(/^[a-zA-Z][a-zA-Z0-9_-]{0,79}$/), description: z.string().max(500),
  instructions: z.string().min(1).max(50_000), executionMode: z.literal('instruction_only'), scriptsDeclared: z.literal(false),
}).strict();
export const memoryManifestSchema = z.object({ applicationId: z.uuid(), memberKey: z.string().min(1).max(80), text: z.string().max(50_000) }).strict();
export const mcpManifestSchema = z.object({
  url: z.url(), transport: z.literal('streamable-http'), readOnly: z.literal(true),
  allowedTools: z.array(z.string().regex(/^[a-zA-Z_][a-zA-Z0-9_.-]{0,79}$/)).min(1).max(32),
}).strict();
export const createAgentResourceSchema = z.discriminatedUnion('type', [
  z.object({ type: z.literal('skill'), name: z.string().min(1).max(120), manifest: skillManifestSchema }).strict(),
  z.object({ type: z.literal('memory'), name: z.string().min(1).max(120), manifest: memoryManifestSchema }).strict(),
  z.object({ type: z.literal('mcp'), name: z.string().min(1).max(120), manifest: mcpManifestSchema }).strict(),
]);
type ResourceInput = z.infer<typeof createAgentResourceSchema>;
type Execution = Awaited<ReturnType<import('./agent-execution-repository').DrizzleAgentExecutionRepository['authorizeExecution']>>;

/** 小正文复用现有版本表；不把大文件或脚本悄悄降级成本地持久存储。 */
export class AgentRuntimeResources {
  constructor(private readonly db: t.Database, private readonly env: Env) {}

  async create(scope: AgentApplicationScope, input: ResourceInput) {
    if (input.type === 'mcp') {
      const url = new URL(input.manifest.url);
      if (url.search || url.hash) throw new AppError(400, 'MCP 地址不能包含查询参数或秘密', 'INVALID_MCP_URL');
      await validateUrl(url.href, this.env.MOCK_PROVIDER_ENABLED);
    }
    if (input.type === 'memory') {
      const [app] = await this.db.select().from(t.agentApplications).where(and(eq(t.agentApplications.id, input.manifest.applicationId), eq(t.agentApplications.workspaceId, scope.workspaceId), eq(t.agentApplications.ownerUserId, scope.userId), isNull(t.agentApplications.archivedAt)));
      if (!app) throw new AppError(404, '应用不存在', 'APPLICATION_NOT_FOUND');
    }
    const id = randomUUID(), versionId = randomUUID();
    const contentHash = input.type === 'skill' ? sha256(input.manifest.instructions) : input.type === 'memory' ? agentApplicationHash({ revision: 1, manifest: input.manifest }) : agentApplicationHash(input.manifest);
    await this.db.transaction(async tx => {
      await tx.insert(t.agentResources).values({ id, workspaceId: scope.workspaceId, ownerUserId: scope.userId, type: input.type, name: input.name, currentRevision: 1 });
      await tx.insert(t.agentResourceVersions).values({ id: versionId, workspaceId: scope.workspaceId, ownerUserId: scope.userId, resourceId: id, revision: 1, schemaVersion: 'agent-resource/0.1.0', contentHash, manifest: input.manifest, createdByUserId: scope.userId });
    });
    return { id, versionId, revision: 1, contentHash };
  }

  async list(scope: AgentApplicationScope) {
    const rows = await this.db.select({ id: t.agentResources.id, name: t.agentResources.name, type: t.agentResources.type, currentRevision: t.agentResources.currentRevision, versionId: t.agentResourceVersions.id, manifest: t.agentResourceVersions.manifest })
      .from(t.agentResources).innerJoin(t.agentResourceVersions, and(eq(t.agentResources.id, t.agentResourceVersions.resourceId), eq(t.agentResources.currentRevision, t.agentResourceVersions.revision)))
      .where(and(eq(t.agentResources.workspaceId, scope.workspaceId), eq(t.agentResources.ownerUserId, scope.userId), inArray(t.agentResources.type, ['skill', 'mcp', 'memory']), isNull(t.agentResources.archivedAt))).orderBy(desc(t.agentResources.updatedAt)).limit(100);
    return rows.map(({ manifest, ...row }) => ({ ...row, ...(row.type === 'memory' ? { applicationId: manifest.applicationId, memberKey: manifest.memberKey } : {}), ...(row.type==='skill'?{executionMode:manifest.executionMode,scriptsDeclared:manifest.scriptsDeclared}:{} ) }));
  }

  async checkpoint(context: Execution, memberKey: string) {
    this.member(context, memberKey);
    // Only the immediately preceding successful state is eligible. Searching
    // older versions could resurrect a checkpoint discarded by a topology change.
    const [previous]=await this.db.select().from(t.agentRuns).where(and(eq(t.agentRuns.sessionId,context.run.sessionId),eq(t.agentRuns.workspaceId,context.run.workspaceId),eq(t.agentRuns.ownerUserId,context.run.ownerUserId),eq(t.agentRuns.status,'succeeded'))).orderBy(desc(t.agentRuns.createdAt)).limit(1);
    if(!previous)return {checkpoint:null};
    const previousSnapshot=frozenAgentSnapshotSchema.parse(JSON.parse(previous.snapshot));
    if(agentStateCompatibility(previousSnapshot)!==agentStateCompatibility(context.snapshot))return {checkpoint:null,stateReset:true,reason:'CONFIGURATION_STRUCTURE_CHANGED'};
    const versionId=previous.applicationVersionId;
    const name = `checkpoint:${sha256(`${context.run.sessionId}:${versionId}:${memberKey}`)}`;
    const rows = await this.db.select({ version: t.agentResourceVersions }).from(t.agentResources).innerJoin(t.agentResourceVersions, eq(t.agentResourceVersions.resourceId, t.agentResources.id))
      .where(and(eq(t.agentResources.name, name), eq(t.agentResources.type, 'configuration'), eq(t.agentResources.workspaceId, context.run.workspaceId), eq(t.agentResources.ownerUserId, context.run.ownerUserId)))
      .orderBy(desc(t.agentResourceVersions.revision)).limit(100);
    for (const { version } of rows) {
      const manifest = version.manifest;
      if (manifest.sessionId !== context.run.sessionId || manifest.applicationVersionId !== versionId || manifest.memberKey !== memberKey || manifest.sourceRunId!==previous.id) continue;
      const [source] = await this.db.select({ status: t.agentRuns.status }).from(t.agentRuns).where(and(eq(t.agentRuns.id, String(manifest.sourceRunId)), eq(t.agentRuns.workspaceId, context.run.workspaceId), eq(t.agentRuns.ownerUserId, context.run.ownerUserId)));
      // 未知/失败/取消来源不能恢复为可执行上下文，避免重做未决副作用。
      if (source?.status !== 'succeeded') continue;
      if (agentApplicationHash(manifest) !== version.contentHash || typeof manifest.stateJson !== 'string' || sha256(manifest.stateJson) !== manifest.hash) throw new AppError(409, '检查点完整性校验失败', 'CHECKPOINT_HASH_MISMATCH');
      return { checkpoint: { checkpointId: version.id, ...manifest } };
    }
    return { checkpoint: null };
  }

  async saveCheckpoint(context: Execution, input: { memberKey: string; frameworkVersion: '2.0.8'; stateSchemaVersion: 'agentscope-state/2.0.8'; stateJson: string; hash: string; boundary: 'reply_completed' }) {
    this.member(context, input.memberKey);
    if (Buffer.byteLength(input.stateJson) > 256 * 1024) throw new AppError(413, '检查点超过当前小正文上限，不能丢弃后声称已保存', 'CHECKPOINT_TOO_LARGE');
    if (sha256(input.stateJson) !== input.hash) throw new AppError(400, '检查点摘要不符', 'CHECKPOINT_HASH_MISMATCH');
    const state = JSON.parse(input.stateJson);
    if (!state || typeof state !== 'object' || Array.isArray(state)) throw new AppError(400, '检查点状态格式无效', 'CHECKPOINT_INVALID');
    const name = `checkpoint:${sha256(`${context.run.sessionId}:${context.run.applicationVersionId}:${input.memberKey}`)}`;
    const manifest = { kind: 'agent-checkpoint', sessionId: context.run.sessionId, applicationVersionId: context.run.applicationVersionId!, sourceRunId: context.run.id, ...input };
    const contentHash = agentApplicationHash(manifest);
    return this.db.transaction(async tx => {
      const [run] = await tx.select().from(t.agentRuns).where(eq(t.agentRuns.id, context.run.id)).for('update');
      if (run.leaseEpoch !== context.run.leaseEpoch || run.status !== 'running' || !run.leaseUntil || run.leaseUntil <= new Date()) throw new AppError(409, '检查点执行身份已失效', 'STALE_LEASE');
      await tx.select().from(t.agentSessions).where(eq(t.agentSessions.id, run.sessionId)).for('update');
      let [resource] = await tx.select().from(t.agentResources).where(and(eq(t.agentResources.name, name), eq(t.agentResources.type, 'configuration'), eq(t.agentResources.workspaceId, run.workspaceId), eq(t.agentResources.ownerUserId, run.ownerUserId))).for('update');
      if (!resource) {
        const id = randomUUID();
        await tx.insert(t.agentResources).values({ id, workspaceId: run.workspaceId, ownerUserId: run.ownerUserId, name, type: 'configuration', currentRevision: 0 });
        [resource] = await tx.select().from(t.agentResources).where(eq(t.agentResources.id, id));
      }
      const [existing] = await tx.select().from(t.agentResourceVersions).where(and(eq(t.agentResourceVersions.resourceId, resource.id), eq(t.agentResourceVersions.contentHash, contentHash)));
      if (existing) return { checkpointId: existing.id };
      const versionId = randomUUID(), revision = resource.currentRevision + 1;
      await tx.insert(t.agentResourceVersions).values({ id: versionId, resourceId: resource.id, workspaceId: run.workspaceId, ownerUserId: run.ownerUserId, revision, schemaVersion: 'agent-checkpoint/0.1.0', contentHash, manifest, createdByUserId: run.ownerUserId });
      await tx.update(t.agentResources).set({ currentRevision: revision }).where(eq(t.agentResources.id, resource.id));
      return { checkpointId: versionId };
    });
  }

  private async version(context: Execution, id: string, type: 'skill' | 'mcp') {
    const ids = context.snapshot.members.flatMap(member => type === 'skill' ? member.skillVersionIds : member.mcpConnectionIds);
    if (!ids.includes(id)) throw new AppError(404, '资源未绑定到当前执行版本', 'RESOURCE_NOT_FOUND');
    const [row] = await this.db.select({ version: t.agentResourceVersions, resource: t.agentResources }).from(t.agentResourceVersions).innerJoin(t.agentResources, eq(t.agentResources.id, t.agentResourceVersions.resourceId))
      .where(and(eq(t.agentResourceVersions.id, id), eq(t.agentResourceVersions.workspaceId, context.run.workspaceId), eq(t.agentResourceVersions.ownerUserId, context.run.ownerUserId), eq(t.agentResources.type, type), isNull(t.agentResources.archivedAt)));
    if (!row) throw new AppError(404, '资源版本不可用', 'RESOURCE_NOT_FOUND');
    return row.version;
  }

  async skill(context: Execution, id: string) {
    const version = await this.version(context, id, 'skill');
    const manifest = skillManifestSchema.parse(version.manifest);
    if (sha256(manifest.instructions) !== version.contentHash) throw new AppError(409, 'Skill 版本内容校验失败', 'RESOURCE_HASH_MISMATCH');
    return { resourceVersionId: id, contentHash: version.contentHash, ...manifest };
  }

  private member(context: Execution, key: string) {
    const member = context.snapshot.members.find(member => member.key === key);
    if (!member) throw new AppError(404, '成员不属于当前执行版本', 'MEMBER_NOT_FOUND');
    return member;
  }

  async queryMemory(context: Execution, memberKey: string, limit: number) {
    const member = this.member(context, memberKey), ids = member.memoryResourceIds ?? [];
    if (!ids.length) return { items: [] };
    const rows = await this.db.select({ resource: t.agentResources, version: t.agentResourceVersions }).from(t.agentResources).innerJoin(t.agentResourceVersions, and(eq(t.agentResources.id, t.agentResourceVersions.resourceId), eq(t.agentResources.currentRevision, t.agentResourceVersions.revision)))
      .where(and(inArray(t.agentResources.id, ids), eq(t.agentResources.type, 'memory'), eq(t.agentResources.workspaceId, context.run.workspaceId), eq(t.agentResources.ownerUserId, context.run.ownerUserId), isNull(t.agentResources.archivedAt)));
    const [version] = await this.db.select({ applicationId: t.agentApplicationVersions.applicationId }).from(t.agentApplicationVersions).where(eq(t.agentApplicationVersions.id, context.run.applicationVersionId!));
    return { items: rows.slice(0, limit).map(row => {
      const manifest = memoryManifestSchema.parse(row.version.manifest);
      if (manifest.applicationId !== version.applicationId || manifest.memberKey !== memberKey) throw new AppError(403, '记忆绑定越过应用或成员范围', 'MEMORY_SCOPE_MISMATCH');
      if (agentApplicationHash({ revision: row.version.revision, manifest }) !== row.version.contentHash) throw new AppError(409, '记忆内容校验失败', 'RESOURCE_HASH_MISMATCH');
      return { memoryItemId: row.resource.id, revision: row.version.revision, memoryVersionId: row.version.id, text: manifest.text, contentHash: sha256(manifest.text), selected: true };
    }) };
  }

  async casMemory(context: Execution, memberKey: string, input: { memoryItemId: string; expectedRevision: number; text: string; operationId: string }) {
    const member = this.member(context, memberKey);
    if (!member.memoryResourceIds?.includes(input.memoryItemId)) throw new AppError(404, '记忆未绑定', 'MEMORY_NOT_FOUND');
    if (member.memoryWrite !== 'append_reply' || member.memoryResourceIds[0] !== input.memoryItemId) throw new AppError(403, '当前成员仅允许读取记忆', 'MEMORY_READ_ONLY');
    const requestHash = agentApplicationHash({ memberKey, ...input });
    return this.db.transaction(async tx => {
      const [run] = await tx.select().from(t.agentRuns).where(eq(t.agentRuns.id, context.run.id)).for('update');
      if (run.leaseEpoch !== context.run.leaseEpoch || run.status !== 'running' || !run.leaseUntil || run.leaseUntil <= new Date()) throw new AppError(409, '执行身份已失效', 'STALE_LEASE');
      const [prior] = await tx.select().from(t.agentOperationLedger).where(and(eq(t.agentOperationLedger.runId, run.id), eq(t.agentOperationLedger.operationId, input.operationId)));
      if (prior) {
        if (prior.requestHash !== requestHash) throw new AppError(409, '操作幂等键内容冲突', 'IDEMPOTENCY_CONFLICT');
        return { revision: Number(prior.resultRef) };
      }
      const [resource] = await tx.select().from(t.agentResources).where(and(eq(t.agentResources.id, input.memoryItemId), eq(t.agentResources.workspaceId, run.workspaceId), eq(t.agentResources.ownerUserId, run.ownerUserId), eq(t.agentResources.type, 'memory'), isNull(t.agentResources.archivedAt))).for('update');
      if (!resource) throw new AppError(404, '记忆不存在', 'MEMORY_NOT_FOUND');
      if (resource.currentRevision !== input.expectedRevision) throw new AppError(409, '记忆版本已更新', 'REVISION_CONFLICT');
      const [previous] = await tx.select().from(t.agentResourceVersions).where(and(eq(t.agentResourceVersions.resourceId, resource.id), eq(t.agentResourceVersions.revision, resource.currentRevision)));
      const manifest = memoryManifestSchema.parse(previous.manifest);
      const [version] = await tx.select().from(t.agentApplicationVersions).where(eq(t.agentApplicationVersions.id, run.applicationVersionId!));
      if (manifest.applicationId !== version.applicationId || manifest.memberKey !== memberKey) throw new AppError(403, '记忆范围不符', 'MEMORY_SCOPE_MISMATCH');
      const revision = resource.currentRevision + (manifest.text === input.text ? 0 : 1);
      if (revision !== resource.currentRevision) {
        const nextManifest = { ...manifest, text: input.text };
        await tx.insert(t.agentResourceVersions).values({ id: randomUUID(), resourceId: resource.id, workspaceId: run.workspaceId, ownerUserId: run.ownerUserId, revision, schemaVersion: 'agent-resource/0.1.0', contentHash: agentApplicationHash({ revision, manifest: nextManifest }), manifest: nextManifest, createdByUserId: run.ownerUserId });
        await tx.update(t.agentResources).set({ currentRevision: revision }).where(eq(t.agentResources.id, resource.id));
      }
      await tx.insert(t.agentOperationLedger).values({ id: randomUUID(), workspaceId: run.workspaceId, ownerUserId: run.ownerUserId, runId: run.id, operationId: input.operationId, operationType: 'memory.cas', requestHash, status: 'succeeded', resultRef: String(revision) });
      return { revision };
    });
  }

  async mcp(context: Execution, id: string, method: 'list' | 'call', input?: { name: string; arguments: Record<string, unknown>; operationId: string }) {
    const version = await this.version(context, id, 'mcp'), manifest = mcpManifestSchema.parse(version.manifest);
    if (agentApplicationHash(manifest) !== version.contentHash) throw new AppError(409, 'MCP 配置校验失败', 'RESOURCE_HASH_MISMATCH');
    if (method === 'call' && (!input || !manifest.allowedTools.includes(input.name))) throw new AppError(403, '工具未授权', 'TOOL_NOT_ALLOWED');
    const requestHash = input ? agentApplicationHash({ resourceVersionId: id, name: input.name, arguments: input.arguments }) : '';
    if (method === 'call') {
      // 已确认结果及未知提交的重放不得依赖上游在线，也不能再次握手/调用。
      const saved = await this.db.transaction(async tx => {
        const [run] = await tx.select().from(t.agentRuns).where(eq(t.agentRuns.id, context.run.id)).for('update');
        if (run.status !== 'running' || run.leaseEpoch !== context.run.leaseEpoch || !run.leaseUntil || run.leaseUntil <= new Date()) throw new AppError(409, '执行身份已失效', 'STALE_LEASE');
        const [prior] = await tx.select().from(t.agentOperationLedger).where(and(eq(t.agentOperationLedger.runId, run.id), eq(t.agentOperationLedger.operationId, input!.operationId)));
        if (!prior) return null;
        if (prior.requestHash !== requestHash) throw new AppError(409, '工具操作幂等键内容冲突', 'IDEMPOTENCY_CONFLICT');
        if (prior.status !== 'succeeded' || !prior.resultRef) throw new AppError(409, '工具结果尚未确认，不重复调用', 'TOOL_RESULT_UNKNOWN');
        const [result] = await tx.select().from(t.agentResourceVersions).where(and(eq(t.agentResourceVersions.id, prior.resultRef), eq(t.agentResourceVersions.workspaceId, run.workspaceId), eq(t.agentResourceVersions.ownerUserId, run.ownerUserId)));
        if (!result || agentApplicationHash(result.manifest) !== result.contentHash) throw new AppError(409, '工具结果校验失败', 'RESOURCE_HASH_MISMATCH');
        return result.manifest.result as Record<string, unknown>;
      });
      if (saved) return saved;
    }
    let session: string | undefined, requestId = 0;
    const rpc = async (rpcMethod: string, params: unknown, notification = false) => {
      const fetched = await safeFetch(manifest.url, { method: 'POST', headers: { 'Content-Type': 'application/json', Accept: 'application/json, text/event-stream', 'MCP-Protocol-Version': '2025-03-26', ...(session ? { 'Mcp-Session-Id': session } : {}) }, body: JSON.stringify({ jsonrpc: '2.0', ...(!notification ? { id: ++requestId } : {}), method: rpcMethod, params }), signal: AbortSignal.timeout(15_000) }, this.env.MOCK_PROVIDER_ENABLED);
      try {
        if (!fetched.response.ok) throw new AppError(502, 'MCP 服务请求失败', 'MCP_REQUEST_FAILED');
        const offered = fetched.response.headers.get('mcp-session-id');
        if (offered) { if (!/^[\x21-\x7e]{1,200}$/.test(offered)) throw new AppError(502, 'MCP 会话标识无效', 'MCP_INVALID_RESPONSE'); session = offered; }
        if (notification) { await fetched.response.body?.cancel(); return {}; }
        // 本批只接支持JSON响应的Streamable HTTP，SSE型响应明确拒绝而非错误解析。
        if (!fetched.response.headers.get('content-type')?.includes('application/json')) throw new AppError(502, '当前MCP响应传输尚未支持', 'MCP_TRANSPORT_UNSUPPORTED');
        const data = JSON.parse((await limitedBody(fetched.response, 256 * 1024)).toString()) as { id: number; result?: Record<string, unknown>; error?: unknown };
        if (data.id !== requestId || data.error || !data.result) throw new AppError(502, 'MCP 返回错误或响应身份不符', 'MCP_INVALID_RESPONSE');
        return data.result;
      } finally { await fetched.close(); }
    };
    const initialized = await rpc('initialize', { protocolVersion: '2025-03-26', capabilities: {}, clientInfo: { name: 'ai-studio', version: '0.1.0' } });
    if (initialized.protocolVersion !== '2025-03-26') throw new AppError(502, 'MCP 协议版本尚未支持', 'MCP_PROTOCOL_UNSUPPORTED');
    await rpc('notifications/initialized', {}, true);
    const available = await rpc('tools/list', {});
    const tools = z.array(z.object({ name: z.string(), description: z.string().optional(), inputSchema: z.record(z.string(), z.unknown()), annotations: z.object({ readOnlyHint: z.boolean().optional() }).passthrough().optional() }).passthrough()).parse(available.tools);
    const allowed = tools.filter(tool => manifest.allowedTools.includes(tool.name) && tool.annotations?.readOnlyHint === true);
    if (method === 'list') return { tools: allowed };
    if (!allowed.some(tool => tool.name === input!.name)) throw new AppError(403, 'MCP 服务未声明该工具只读', 'TOOL_NOT_ALLOWED');
    const existing = await this.db.transaction(async tx => {
      const [run] = await tx.select().from(t.agentRuns).where(eq(t.agentRuns.id, context.run.id)).for('update');
      if (run.status !== 'running' || run.leaseEpoch !== context.run.leaseEpoch || !run.leaseUntil || run.leaseUntil <= new Date()) throw new AppError(409, '执行身份已失效', 'STALE_LEASE');
      const [prior] = await tx.select().from(t.agentOperationLedger).where(and(eq(t.agentOperationLedger.runId, run.id), eq(t.agentOperationLedger.operationId, input!.operationId)));
      if (prior) {
        if (prior.requestHash !== requestHash) throw new AppError(409, '工具操作幂等键内容冲突', 'IDEMPOTENCY_CONFLICT');
        if (prior.status !== 'succeeded' || !prior.resultRef) throw new AppError(409, '工具结果尚未确认，不重复调用', 'TOOL_RESULT_UNKNOWN');
        const [result] = await tx.select().from(t.agentResourceVersions).where(and(eq(t.agentResourceVersions.id, prior.resultRef), eq(t.agentResourceVersions.workspaceId, run.workspaceId), eq(t.agentResourceVersions.ownerUserId, run.ownerUserId)));
        if (!result || agentApplicationHash(result.manifest) !== result.contentHash) throw new AppError(409, '工具结果校验失败', 'RESOURCE_HASH_MISMATCH');
        return result.manifest.result as Record<string, unknown>;
      }
      await tx.insert(t.agentOperationLedger).values({ id: randomUUID(), workspaceId: run.workspaceId, ownerUserId: run.ownerUserId, runId: run.id, operationId: input!.operationId, operationType: 'mcp.call', requestHash, status: 'submitted' });
      return null;
    });
    if (existing) return existing;
    try {
      const result = await rpc('tools/call', { name: input!.name, arguments: input!.arguments });
      await this.db.transaction(async tx => {
        const resourceId = randomUUID(), versionId = randomUUID();
        const manifest: typeof t.agentResourceVersions.$inferInsert.manifest = JSON.parse(JSON.stringify({ kind: 'mcp-result', runId: context.run.id, operationId: input!.operationId, result }));
        await tx.insert(t.agentResources).values({ id: resourceId, workspaceId: context.run.workspaceId, ownerUserId: context.run.ownerUserId, type: 'configuration', name: '工具操作结果', currentRevision: 1 });
        await tx.insert(t.agentResourceVersions).values({ id: versionId, resourceId, workspaceId: context.run.workspaceId, ownerUserId: context.run.ownerUserId, revision: 1, schemaVersion: 'agent-tool-result/0.1.0', contentHash: agentApplicationHash(manifest), manifest, createdByUserId: context.run.ownerUserId });
        // 保存已提交操作的真实结果是对账，不授予失效epoch继续执行的权限。
        await tx.update(t.agentOperationLedger).set({ status: 'succeeded', resultRef: versionId }).where(and(eq(t.agentOperationLedger.runId, context.run.id), eq(t.agentOperationLedger.operationId, input!.operationId)));
      });
      return result;
    } catch (error) {
      await this.db.update(t.agentOperationLedger).set({ status: 'unknown', lastErrorCode: 'MCP_RESULT_UNKNOWN', lastError: '工具提交后结果无法确认；未自动重试' }).where(and(eq(t.agentOperationLedger.runId, context.run.id), eq(t.agentOperationLedger.operationId, input!.operationId), eq(t.agentOperationLedger.status, 'submitted')));
      throw error;
    }
  }
}
