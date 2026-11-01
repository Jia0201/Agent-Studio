import { readFileSync } from 'node:fs';
import { createHash } from 'node:crypto';
import { describe, expect, it } from 'vitest';
import { z } from 'zod';
import { frozenAgentSnapshotSchema, registerAgentExecutionSchema, finishAgentExecutionSchema } from '../../packages/contracts/agent/executions';
import { authorizedAgentSnapshotSchema } from '../../packages/contracts/agent/execution-wire';

const read = (path: string) => JSON.parse(readFileSync(new URL(`../../packages/contracts/agent/${path}`, import.meta.url), 'utf8'));
const fixture = read('fixtures/agent-execution.json');
const canonical = (value: unknown): unknown => Array.isArray(value) ? value.map(canonical) : value && typeof value === 'object'
  ? Object.fromEntries(Object.entries(value).sort(([a], [b]) => a.localeCompare(b)).map(([key, item]) => [key, canonical(item)])) : value;

describe('Agent 执行跨语言正式传输合同', () => {
  it('同一固定fixture分别验证存储、授权传输、register和finish', () => {
    expect(frozenAgentSnapshotSchema.parse(fixture.storedSnapshot).members[0].model.parameterDefinitionVersion).toBe(3);
    expect(authorizedAgentSnapshotSchema.parse(fixture.authorizedSnapshot).snapshotHash).toMatch(/^[a-f0-9]{64}$/);
    expect(registerAgentExecutionSchema.parse(fixture.register).runtimeImageDigest).toBe(`sha256:${'c'.repeat(64)}`);
    expect(finishAgentExecutionSchema.parse(fixture.finish).status).toBe('succeeded');
  });
  it('动态凭据仅在内部授权传输，不能写入数据库冻结快照', () => {
    expect(frozenAgentSnapshotSchema.safeParse(fixture.authorizedSnapshot).success).toBe(false);
    expect(authorizedAgentSnapshotSchema.safeParse(fixture.storedSnapshot).success).toBe(false);
    const hash = createHash('sha256').update(JSON.stringify(canonical(fixture.storedSnapshot))).digest('hex');
    expect(fixture.authorizedSnapshot.snapshotHash).toBe(hash);
    expect(JSON.stringify(fixture.storedSnapshot)).not.toContain('fixture-only-not-a-provider-key');
  });
  it('保留版本类型与snapshotHash遗漏导致正式运行失败的回归', () => {
    const invalid = structuredClone(fixture.authorizedSnapshot);
    invalid.members[0].model.parameterDefinitionVersion = '3';
    expect(authorizedAgentSnapshotSchema.safeParse(invalid).success).toBe(false);
    delete invalid.snapshotHash;
    expect(authorizedAgentSnapshotSchema.safeParse(invalid).success).toBe(false);
  });
  it.each([
    ['agent-frozen-snapshot', frozenAgentSnapshotSchema], ['agent-authorized-snapshot', authorizedAgentSnapshotSchema],
    ['agent-register-execution', registerAgentExecutionSchema], ['agent-finish-execution', finishAgentExecutionSchema],
  ] as const)('%s JSON Schema必须与当前Zod完全一致', (name, schema) => {
    expect(read(`schemas/${name}.schema.json`)).toEqual(z.toJSONSchema(schema));
  });
});
