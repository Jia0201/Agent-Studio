// @vitest-environment jsdom
import { readFileSync } from 'node:fs';
import { QueryClient } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { evalFetch, workbenchScope } from '@/shared/api/workbenchServices';
import {
  evalSuiteExportUrl, importEvalSuite, instantiateEvalTemplate, listEvalSuites,
  auditSkillEval, listSkillEvalRuns, saveEvalSuite, saveSkillEvalSuite, startEvalExperiment, submitHumanReview,
} from '@/features/agents/eval/client';
import {
  fetchOtelOverview, fetchOtelTraceDetail, fetchOtelTraces, promoteTraceToEvalSuite,
} from '@/features/records/observability/client';

beforeEach(() => {
  vi.stubGlobal('fetch', vi.fn(async () => Response.json({ items: [] })));
});
afterEach(() => vi.unstubAllGlobals());

it('sends the shared offline experiment samples unchanged', async () => {
  const samples = JSON.parse(readFileSync('../studio-contracts/fixtures/evaluation-agent.json', 'utf8'));
  for (const body of samples.offline_experiments) {
    await startEvalExperiment(body);
    const [path, init] = vi.mocked(fetch).mock.calls.at(-1)!;
    expect(path).toBe('/api/eval/v1/experiments');
    expect(JSON.parse(String(init?.body))).toEqual(body);
  }
});

it.each([
  ['INVALID_EVALUATION_TARGET', '模拟或 Trace 回放'],
  ['INVALID_EVALUATION_FIELD', '评测参数'],
  ['EVALUATION_RUNTIME_UNAVAILABLE', 'Agent 执行网关'],
] as const)('explains %s without resubmitting', async (code, hint) => {
  const status = code === 'EVALUATION_RUNTIME_UNAVAILABLE' ? 503 : 400;
  vi.mocked(fetch).mockResolvedValueOnce(Response.json({ code, message: '内部错误原文' }, { status }));
  await expect(evalFetch(status === 503 ? '/v1/jobs' : '/v1/experiments',
    {method:'POST', body:'{}'})).rejects.toThrow(hint);
  expect(fetch).toHaveBeenCalledTimes(1);
});

it.each([
  ['BUILDER_OPERATION_IN_PROGRESS', '正在处理首轮请求'],
  ['BUILDER_DEFINITION_MISMATCH', '与当前会话绑定的模型不一致'],
] as const)('explains generation conflict %s without resubmitting', async (code, hint) => {
  vi.mocked(fetch).mockResolvedValueOnce(Response.json({ code }, { status: 409 }));
  await expect(evalFetch('/v1/generations', {method:'POST', body:'{}'})).rejects.toThrow(hint);
  expect(fetch).toHaveBeenCalledTimes(1);
});

it('uses only the active session and query scope for evaluation and read-only telemetry', async () => {
  const client = new QueryClient();
  const member = { tenantId: 'tenant-a', workspaceId: 'space-a', userId: 'user-a', role: 'member', tenantRole: 'member' };
  client.setQueryData(['actor'], member);
  const initial = workbenchScope(client);
  expect(initial.slice(0, 3)).toEqual(['space-a', 'user-a', 'member']);
  client.setQueryData(['otel-traces', ...initial], {items: ['private']});
  for (const change of [{ tenantId: 'tenant-b' }, { workspaceId: 'space-b' }, { userId: 'user-b' }, { role: 'admin' }]) {
    client.setQueryData(['actor'], { ...member, ...change });
    expect(client.getQueryData(['otel-traces', ...workbenchScope(client)])).toBeUndefined();
  }
  client.clear();
  await fetchOtelOverview();
  await fetchOtelTraces({ q: 'a&space_id=x', status: 'ok', hasAnomalies: true });
  await fetchOtelTraceDetail('trace-1');
  await listEvalSuites('app-2');
  const requests = vi.mocked(fetch).mock.calls;
  expect(requests.map(([url]) => url)).toEqual([
    '/api/observability/v1/metrics/overview',
    '/api/observability/v1/traces?q=a%26space_id%3Dx&status=ok&has_anomalies=true',
    '/api/observability/v1/traces/trace-1',
    '/api/eval/v1/suites?application_id=app-2',
  ]);
  for (const [, init] of requests) {
    expect(init).toMatchObject({ method: 'GET', credentials: 'same-origin', cache: 'no-store', redirect: 'error' });
    expect(Array.from(new Headers(init?.headers).keys())).toEqual([]);
  }
  expect(() => evalSuiteExportUrl('../other')).toThrow();
  expect(() => fetchOtelTraceDetail('..')).toThrow();
});

it('keeps the edit key and revision, generates independent keys for other writes and sets CSRF', async () => {
  await saveEvalSuite({ id: 'suite', revision: 3, idempotencyKey: 'keep-this-key',
    payload: { application_id: 'agent', name: 'suite', description: '', cases: [], default_graders: [] } });
  await importEvalSuite({ application_id: 'agent', format: 'studio_json', content: '{}' });
  await instantiateEvalTemplate('tp', 'agent');
  await startEvalExperiment({ suite_id: 'suite', candidate_version_id: 'v', trials: 1,
    candidate_target: { runner: 'trace_replay' } });
  await submitHumanReview({ experiment_id: 'exp', case_id: 'case', trial_index: 0, reviewer: 'user',
    passed: false, score: 0, comment: '' });
  await saveSkillEvalSuite({
    name: 'test', description: '', skill: { name: 's', description: '',
      skill_markdown: '# test', files: [] }, trigger_queries: [], benchmark_cases: [],
  }, 'skill-1');
  await auditSkillEval({name:'s',description:'',skill_markdown:'# test',files:[]});
  await promoteTraceToEvalSuite({ traceId: 'trace', applicationId: 'agent', suiteName: 'suite' });
  const requests = vi.mocked(fetch).mock.calls;
  expect(requests.map(([url, init]) => `${init?.method} ${url}`)).toEqual([
    'PATCH /api/eval/v1/suites/suite', 'POST /api/eval/v1/suites/import',
    'POST /api/eval/v1/templates/tp/instantiate?application_id=agent',
    'POST /api/eval/v1/experiments', 'POST /api/eval/v1/reviews',
    'PUT /api/eval/v1/skills/suites/skill-1', 'POST /api/eval/v1/skills/audit',
    'POST /api/eval/v1/datasets/from-traces',
  ]);
  const keys = requests.map(([, init]) => {
    expect(init).toMatchObject({ credentials: 'same-origin', redirect: 'error' });
    const headers = new Headers(init?.headers);
    expect(headers.get('X-Studio-Request')).toBe('1');
    expect(headers.has('Authorization')).toBe(false);
    expect(headers.get('Idempotency-Key')).toBeTruthy();
    return headers.get('Idempotency-Key');
  });
  expect(keys[0]).toBe('keep-this-key');
  expect(new Headers(requests[0][1]?.headers).get('If-Match')).toBe('3');
  expect(new Set(keys).size).toBe(requests.length);
});

it.each([
  [401, 'UNAUTHENTICATED', '登录已过期'],
  [403, 'WORKSPACE_FORBIDDEN', '成员资格'],
  [403, 'CROSS_ORIGIN_DENIED', '来源'],
  [403, 'FORBIDDEN', '拒绝'],
  [503, 'OBSERVABILITY_NOT_CONFIGURED', '服务尚未配置'],
  [502, 'OBSERVABILITY_UNAVAILABLE', '服务暂时不可用，请稍后再试～'],
  [502, 'OBSERVABILITY_SCOPE_MISMATCH', '空间'],
  [500, 'UNEXPECTED', '服务暂时不可用，请稍后再试～'],
] as const)('maps observation %s %s without disclosing service errors', async (status, code, hint) => {
  vi.mocked(fetch).mockResolvedValueOnce(Response.json({ code, message: '内部响应原文' }, { status }));
  const failure = await fetchOtelOverview().catch((err: Error) => err);
  expect(failure).toBeInstanceOf(Error);
  expect((failure as Error).message).toContain(hint);
  expect((failure as Error).message).not.toMatch(/管理员|内部响应原文/);
  expect(fetch).toHaveBeenCalledTimes(1);
});

it('identifies a missing published target model before dispatch without retrying', async () => {
  vi.mocked(fetch).mockResolvedValueOnce(Response.json({
    code:'EVALUATION_TARGET_MODEL_UNAVAILABLE', message:'内部错误原文',
  }, {status:422}));
  await expect(evalFetch('/v1/jobs', {method:'POST', key:'test', body:'{}'}))
    .rejects.toThrow('被测版本绑定的模型已删除或不可用');
  expect(fetch).toHaveBeenCalledTimes(1);
});

it('requests only read-only Skill history for the selected suite', async () => {
  await listSkillEvalRuns('suite-1');
  expect(fetch).toHaveBeenCalledTimes(1);
  expect(fetch).toHaveBeenCalledWith('/api/eval/v1/skills/runs?suite_id=suite-1', expect.objectContaining({method:'GET'}));
});

it('distinguishes service authentication from unknown submission and does not retry', async () => {
  vi.mocked(fetch).mockResolvedValueOnce(Response.json({ code: 'EVALUATION_SERVICE_UNAUTHORIZED' }, { status: 503 }));
  await expect(auditSkillEval({name:'s',description:'',skill_markdown:'# test',files:[]})).rejects.toThrow('服务认证失败');
  vi.mocked(fetch).mockResolvedValueOnce(Response.json({ code: 'EVALUATION_RESULT_UNKNOWN' }, { status: 503 }));
  await expect(auditSkillEval({name:'s',description:'',skill_markdown:'# test',files:[]})).rejects.toThrow('提交结果未知');
  expect(fetch).toHaveBeenCalledTimes(2);
});
