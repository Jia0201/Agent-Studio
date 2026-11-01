import { spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { resolve } from 'node:path';
import Fastify from 'fastify';
import { describe, expect, it } from 'vitest';
import { registerAgentSandbox } from '../../apps/api/agents/sandbox';
import type { Database } from '../../packages/database';
import type { Env } from '../../packages/domain/env';
import type { SandboxEvent, SandboxFinish, SandboxSpec } from '../../packages/contracts/agent/sandbox';
import { assertSandboxEpoch, assertSandboxFinish, assertSandboxGrant, sandboxGrant, sandboxPackageHash, sandboxError, decodeSandboxFile } from '../../packages/domain/agent-sandbox';
import { sha256 } from '../../packages/domain/security';

type Dependencies = NonNullable<Parameters<typeof registerAgentSandbox>[4]>;
type Context = Awaited<ReturnType<Dependencies['executions']['authorizeExecution']>>;
type Execution = Awaited<ReturnType<Dependencies['repository']['reserve']>>['execution'];
function fixture() {
  const id = randomUUID(), ownerUserId = randomUUID(), workspaceId = randomUUID(), operationId = randomUUID(), runId = randomUUID(), resourceVersionId = randomUUID();
  const files = [{ path: 'scripts/main.py', contentBase64: Buffer.from('print("controlled")').toString('base64'), sha256: sha256('print("controlled")') }];
  const spec: SandboxSpec = { schemaVersion: 'skill-sandbox/0.1.0', executionId: id, operationId, tenantId: randomUUID(), workspaceId, ownerUserId, runId, resourceVersionId, environmentVersionId: randomUUID(), memberKey: 'main', leaseEpoch: 3, packageHash: sandboxPackageHash(files), image: `studio/python@sha256:${'a'.repeat(64)}`, entrypoint: files[0].path, files, input: { count: 0 }, timeoutSeconds: 5, maxOutputBytes: 4096, network: { versionId: randomUUID(), mode: 'deny', allowedHosts: [], maxRequests: 0, maxResponseBytes: 1024 } };
  const grantRecord = { id, runEpoch: 3, requestHash: sha256('controlled test grant'), grantExpiresAt: new Date(Date.now() + 60_000) };
  const key = 'controlled-test-grant-key'.repeat(2), grantToken = sandboxGrant(key, grantRecord);
  let status: Execution['status'] = 'pending', resultHash: string | null = null, result: SandboxFinish | null = null, created = false, dispatchCount = 0;
  const events: SandboxEvent[] = [], artifacts: { id: string; name: string; bytes: number; sha256: string }[] = [];
  const check = (executionId: string, token: string) => {
    if (executionId !== id) throw sandboxError(401, 'UNAUTHORIZED', '无效执行');
    assertSandboxGrant(key, token, grantRecord);
  };
  const context = { run: { id: runId, workspaceId, ownerUserId, leaseEpoch: 3n }, snapshot: { members: [{ key: 'main', skillVersionIds: [resourceVersionId] }] } } as Context;
  // 明确的内存账本测试替身，正式实现为 AgentSandboxRepository + MySQL；本测试不冒充数据库验收。
  const repository: Dependencies['repository'] = {
    listPolicies: async () => [], createPolicy: async () => ({ id: randomUUID() }), revokePolicy: async () => ({ revoked: true }),
    createPackage: async () => ({ id: randomUUID(), versionId: resourceVersionId, packageHash: spec.packageHash, status: 'ready' }),
    describe: async () => { throw new Error('此合同不请求 Skill 描述'); },
    getPackage: async () => { throw new Error('此合同不请求包下载'); },
    reserve: async (_context, version, input) => {
      if (version !== resourceVersionId || input.memberKey !== 'main' || input.operationId !== operationId) throw sandboxError(404, 'RESOURCE_NOT_FOUND', '无效冻结绑定');
      const first = !created; created = true;
      const execution: Execution = { ...grantRecord, spec, status, tenantId: spec.tenantId, workspaceId, ownerUserId, runId, operationId, resourceVersionId, policyVersionId: spec.environmentVersionId, memberKey: 'main', leaseUntil: new Date(Date.now() + 60_000), lastSequence: events.length, resultHash, resultAssetId: null, errorCode: null, createdAt: new Date(), completedAt: null };
      return { created: first, grantToken, execution };
    },
    claim: async (executionId, token) => {
      check(executionId, token);
      if (status !== 'pending') return { accepted: false, executionId: id, status } as Awaited<ReturnType<Dependencies['repository']['claim']>>;
      status = 'running'; return { accepted: true, spec };
    },
    event: async (executionId, token, input) => {
      check(executionId, token); assertSandboxEpoch(3, input.leaseEpoch);
      if (input.sequence !== events.length + 1) throw sandboxError(409, 'EVENT_ORDER', '事件顺序不符');
      events.push(input); return { accepted: true, duplicate: false };
    },
    artifact: async (executionId, token, input) => {
      check(executionId, token); assertSandboxEpoch(3, input.leaseEpoch);
      const bytes = decodeSandboxFile({ path: input.outputKey, contentBase64: input.contentBase64, sha256: input.sha256 });
      const asset = { id: randomUUID(), name: input.outputKey, bytes: bytes.length, sha256: input.sha256 }; artifacts.push(asset);
      return { assetId: asset.id, bytes: bytes.length, sha256: input.sha256 };
    },
    finish: async (executionId, token, input) => {
      check(executionId, token); assertSandboxEpoch(3, input.leaseEpoch);
      resultHash = assertSandboxFinish(status, resultHash, input, spec.maxOutputBytes); result = input; status = input.status;
      return { accepted: true, duplicate: false, executionId: id, status: input.status, resultAssetId: randomUUID() };
    },
    unknown: async () => { if (!['succeeded', 'failed', 'timed_out'].includes(status)) status = 'unknown'; },
    result: async scope => {
      if (scope.userId !== ownerUserId || scope.workspaceId !== workspaceId) throw sandboxError(404, 'NOT_FOUND', '执行不存在');
      return { executionId: id, status, errorCode: null, resultAssetId: null, result, artifacts, events };
    },
    asset: async () => ({ bytes: Buffer.from('controlled'), name: 'result.txt' }),
  };
  const dependencies: Dependencies = { repository, executions: { authorizeExecution: async (receivedId, receivedToken, epoch) => {
    if (receivedId !== runId || receivedToken !== 'runtime-test-token' || epoch !== 3) throw sandboxError(401, 'EXECUTION_UNAUTHORIZED', '无效执行'); return context;
  } }, configured: () => true, dispatch: async () => { dispatchCount++; throw new Error('controlled transport lost'); } };
  return { id, spec, grantToken, context, dependencies, events, artifacts, ownerUserId, workspaceId, operationId, runId, resourceVersionId, dispatchCount: () => dispatchCount };
}
async function server(test: ReturnType<typeof fixture>) {
  const app = Fastify({ logger: false });
  registerAgentSandbox(app, {} as Database, {} as Env, undefined, test.dependencies);
  await app.listen({ host: '127.0.0.1', port: 0 }); return app;
}
function broker(baseURL: string, executionId: string, grantToken: string) {
  return new Promise<{ statusCode: number; body: { status: string } }>((done, reject) => {
    const process = spawn(resolve('apps/agent-runtime/.venv/bin/python'), [resolve('tests/contract/fixtures/controlled_sandbox_broker.py')], {
      env: { ...globalThis.process.env, PYTHONPATH: resolve('apps/skill-sandbox'), SKILL_SANDBOX_AUTH_KEY: 'controlled-broker-key'.repeat(3), SKILL_SANDBOX_CONTROL_PLANE_URL: baseURL }, stdio: ['pipe', 'pipe', 'pipe'],
    });
    let stdout = '', stderr = ''; process.stdout.on('data', value => { stdout += value.toString(); }); process.stderr.on('data', value => { stderr += value.toString(); });
    process.on('error', reject); process.on('close', code => {
      if (code !== 0) reject(new Error(`受控 broker 失败: ${stderr.slice(-1000)}`));
      else { try { done(JSON.parse(stdout)); } catch (error) { reject(error); } }
    });
    process.stdin.end(JSON.stringify({ request: { executionId, grantToken }, headers: { authorization: `Bearer ${'controlled-broker-key'.repeat(3)}` } }) + '\n');
  });
}
describe('平台沙箱 HTTP 合同（内存账本边界；无厂商、无远程库）', () => {
  it('Python 正式 broker → Fastify claim → 真实 HTTP 事件/产物/finish，重复调用不执行', async () => {
    const test = fixture(), app = await server(test);
    try {
      const address = app.server.address(); if (!address || typeof address === 'string') throw new Error('监听失败');
      const url = `http://127.0.0.1:${address.port}`;
      expect(await broker(url, test.id, test.grantToken)).toMatchObject({ statusCode: 200, body: { status: 'succeeded' } });
      expect(test.events.map(event => event.sequence)).toEqual([1, 2, 3]);
      expect(test.events.map(event => event.event.type)).toEqual(['script.started', 'artifact.saved', 'script.completed']);
      expect(test.artifacts[0].sha256).toBe(sha256('controlled-output-not-host-script'));
      expect((await broker(url, test.id, test.grantToken)).body.status).toBe('not_started');
      expect(test.events).toHaveLength(3);
    } finally { await app.close(); }
  }, 20_000);
  it('内部错误不回显脚本输入、令牌或原始异常', async () => {
    const test = fixture(), app = await server(test);
    try {
      const response = await app.inject({ method: 'POST', url: `/internal/skill-executions/${test.id}/claim`, headers: { authorization: 'Bearer never-log-this-key' }, payload: {} });
      expect(response.statusCode).toBe(401); expect(response.body).not.toContain('never-log-this-key');
      expect(response.headers['cache-control']).toBe('private, no-store');
      const unscoped = await app.inject({ method: 'POST', url: `/internal/skill-executions/${test.id}/claim`, headers: { authorization: test.grantToken }, payload: {} });
      expect(unscoped.statusCode).toBe(401);
      const invalid = await app.inject({ method: 'POST', url: `/internal/skill-executions/${test.id}/finish`, payload: { leaseEpoch: 3, status: 'succeeded', apiKey: 'never-log-this-key' } });
      expect(invalid.statusCode).toBe(400); expect(invalid.body).not.toContain('never-log-this-key');
    } finally { await app.close(); }
  });
  it('派发响应未知后，相同操作重试只读取结果，不二次派发', async () => {
    const test = fixture(), app = await server(test);
    try {
      const request = { method: 'POST' as const, url: `/internal/agent-runs/${test.runId}/skills/${test.resourceVersionId}/invoke`, headers: { authorization: 'Bearer runtime-test-token', 'x-agent-run-id': test.runId, 'x-agent-lease-epoch': '3' }, payload: { memberKey: 'main', operationId: test.operationId, input: {} } };
      expect((await app.inject(request)).json().status).toBe('unknown');
      expect((await app.inject(request)).json().status).toBe('unknown');
      expect(test.dispatchCount()).toBe(1);
      expect((await app.inject({ ...request, headers: { ...request.headers, 'x-agent-lease-epoch': '2' } })).statusCode).toBe(401);
    } finally { await app.close(); }
  });
});
