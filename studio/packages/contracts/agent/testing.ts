import { z } from 'zod';
export const agentTestCaseSchema = z.object({
  id: z.string().regex(/^[a-zA-Z0-9_-]{1,80}$/), name: z.string().trim().min(1).max(120), input: z.string().min(1).max(10000),
  expectedText: z.string().max(10000), mustCall: z.array(z.string().min(1).max(120)).max(32), mustNotCall: z.array(z.string().min(1).max(120)).max(32),
}).strict();
export const agentTestSuiteSchema = z.object({ name: z.string().trim().min(1).max(120), applicationId: z.uuid(), cases: z.array(agentTestCaseSchema).min(1).max(20) }).strict().superRefine((value, ctx) => {
  if (new Set(value.cases.map(item => item.id)).size !== value.cases.length) ctx.addIssue({ code: 'custom', path: ['cases'], message: '用例标识不能重复' });
  for (const [i, item] of value.cases.entries()) if (item.mustCall.some(tool => item.mustNotCall.includes(tool))) ctx.addIssue({ code: 'custom', path: ['cases', i], message: '同一工具不能同时必调和禁止' });
});
export const startAgentTestBatchSchema = z.object({ suiteVersionId: z.uuid(), candidateVersionId: z.uuid(), baselineVersionId: z.uuid().optional(), confirmedRunCount: z.number().int().min(1).max(40) }).strict();
export type AgentTestCase = z.infer<typeof agentTestCaseSchema>;
export type AgentTestSuite = z.infer<typeof agentTestSuiteSchema>;
export function evaluateAgentCase(test: AgentTestCase, run: { status: string; output?: string }, toolNames: string[]) {
  if (!['succeeded', 'failed', 'cancelled', 'timed_out', 'unknown'].includes(run.status)) return { status: 'running' as const, failures: [] as string[] };
  if (run.status !== 'succeeded') return { status: 'failed' as const, failures: [`运行状态：${run.status}`] };
  const failures = [ ...(test.expectedText && !run.output?.includes(test.expectedText) ? ['输出未包含期望文本'] : []), ...test.mustCall.filter(name => !toolNames.includes(name)).map(name => `未调用必需工具：${name}`), ...test.mustNotCall.filter(name => toolNames.includes(name)).map(name => `调用了禁止工具：${name}`) ];
  return { status: failures.length ? 'failed' as const : 'passed' as const, failures };
}
