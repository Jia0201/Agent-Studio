import { randomUUID } from 'node:crypto';
import { describe, expect, it } from 'vitest';
import { getTableConfig } from 'drizzle-orm/mysql-core';
import { sandboxArtifactSchema, sandboxEventSchema, sandboxFinishSchema, sandboxNetworkSchema, type SandboxPackageInput } from '../../packages/contracts/agent/sandbox';
import { assertSandboxEpoch, assertSandboxFinish, assertSandboxGrant, assertSandboxPrivateScope, decodeSandboxFile, sandboxGrant, sandboxPackageHash, validateSandboxPackage } from '../../packages/domain/agent-sandbox';
import { agentSandboxEvents, agentSandboxExecutions, agentSandboxObjects, agentSkillPackages } from '../../packages/database/agent-sandbox-schema';
import { sha256 } from '../../packages/domain/security';

function pack(): SandboxPackageInput {
  const files = [{ path: 'scripts/main.py', content: 'print(STUDIO_INPUT)' }, { path: 'SKILL.md', content: '运行受控脚本' }].map(({ path, content }) => ({ path, contentBase64: Buffer.from(content).toString('base64'), sha256: sha256(content) }));
  return { idempotencyKey: randomUUID(), name: 'sandbox_test', description: '', instructions: '运行受控脚本', policyVersionId: randomUUID(), entrypoint: 'scripts/main.py', files, packageHash: sandboxPackageHash(files) };
}
describe('完整 Skill 包与独立沙箱合同', () => {
  it('清单摘要不依赖文件输入顺序，并校验每个文件的实际内容', () => {
    const input = pack(); expect(sandboxPackageHash(input.files)).toBe(sandboxPackageHash([...input.files].reverse()));
    expect(validateSandboxPackage(input).manifest).toHaveLength(2);
    input.files[0].contentBase64 = Buffer.from('changed').toString('base64');
    expect(() => validateSandboxPackage(input)).toThrow('摘要');
  });
  it.each(['/etc/passwd', '../a.py', 'a/../b.py', '.env', 'a//b.py', 'C:/x.py', 'a\\x.py', 'x\u0000.py'])('拒绝非法路径 %s', path => {
    const input = pack(); input.files[0].path = path; expect(() => validateSandboxPackage(input)).toThrow();
  });
  it('拒绝别名 base64、重复路径、文件目录冲突和缺失完整 Skill 文件', () => {
    const input = pack(); expect(() => decodeSandboxFile({ ...input.files[0], contentBase64: `${input.files[0].contentBase64}\n` })).toThrow();
    expect(() => validateSandboxPackage({ ...input, files: [input.files[0], input.files[0]] })).toThrow();
    const directory = { ...input.files[0], path: 'scripts' };
    const files = [...input.files, directory]; expect(() => validateSandboxPackage({ ...input, files, packageHash: sandboxPackageHash(files) })).toThrow('目录');
    expect(() => validateSandboxPackage({ ...input, files: [input.files[0]] })).toThrow();
  });
  it('不允许附带用户声明的所有者、密钥或任意执行命令', () => {
    expect(() => validateSandboxPackage({ ...pack(), userId: randomUUID(), command: 'sh -c env' } as SandboxPackageInput)).toThrow();
    expect(sandboxArtifactSchema.safeParse({ leaseEpoch: 1, outputKey: 'x', contentBase64: '', sha256: sha256(''), objectKey: 'other/account' }).success).toBe(false);
  });
  it('默认禁止联网；审批目标只允许精确域名，不接受地址或通配符', () => {
    expect(sandboxNetworkSchema.parse({ versionId: randomUUID() }).mode).toBe('deny');
    for (const allowedHosts of [['*.example.com'], ['127.0.0.1'], ['https://example.com'], ['x.example', 'x.example']])
      expect(sandboxNetworkSchema.safeParse({ versionId: randomUUID(), mode: 'approved_https', allowedHosts }).success).toBe(false);
  });
  it('执行授权绑定 ID、epoch、请求摘要和到期时间，不能跨目的重放', () => {
    const key = 'test-only-control-key-not-real'.repeat(2), row = { id: randomUUID(), runEpoch: 3, requestHash: sha256('request'), grantExpiresAt: new Date(Date.now() + 60_000) };
    const token = sandboxGrant(key, row); expect(() => assertSandboxGrant(key, token, row)).not.toThrow();
    for (const changed of [{ id: randomUUID() }, { runEpoch: 4 }, { requestHash: sha256('other') }]) expect(() => assertSandboxGrant(key, token, { ...row, ...changed })).toThrow();
    expect(() => assertSandboxGrant(key, token, row, new Date(Date.now() + 120_000))).toThrow();
    expect(() => assertSandboxEpoch(3, 2)).toThrow('旧执行');
  });
  it('成功要求真实退出码；终态只允许同内容幂等重放', () => {
    expect(sandboxFinishSchema.safeParse({ leaseEpoch: 1, status: 'succeeded' }).success).toBe(false);
    const input = sandboxFinishSchema.parse({ leaseEpoch: 1, status: 'succeeded', exitCode: 0, stdout: '完成' });
    const digest = assertSandboxFinish('running', null, input, 100);
    expect(assertSandboxFinish('succeeded', digest, input, 100)).toBe(digest);
    expect(() => assertSandboxFinish('succeeded', digest, { ...input, stdout: '覆盖' }, 100)).toThrow('覆盖');
    expect(() => assertSandboxFinish('unknown', null, input, 100)).toThrow();
    expect(() => assertSandboxFinish('running', null, input, 1)).toThrow('输出');
  });
  it('私有结果/产物同时校验冻结租户、工作空间、所有者和父记录', () => {
    const scope = { tenantId: randomUUID(), workspaceId: randomUUID(), ownerUserId: randomUUID() };
    expect(() => assertSandboxPrivateScope(scope, scope, scope)).not.toThrow();
    for (const changed of [{ tenantId: randomUUID() }, { workspaceId: randomUUID() }, { ownerUserId: randomUUID() }])
      expect(() => assertSandboxPrivateScope({ ...scope, ...changed }, scope, scope)).toThrow('不存在');
    expect(() => assertSandboxPrivateScope(scope, null, scope)).toThrow();
    expect(() => assertSandboxPrivateScope(scope, scope, { ...scope, ownerUserId: randomUUID() })).toThrow();
  });
  it('事件有固定序号与源 ID，不允许把秘密或脚本任意对象塞进事件', () => {
    const event = { leaseEpoch: 1, operationId: randomUUID(), sourceEventId: randomUUID(), sequence: 1, event: { type: 'script.started', runtime: 'runsc', network: 'none' } };
    expect(sandboxEventSchema.safeParse(event).success).toBe(true);
    expect(sandboxEventSchema.safeParse({ ...event, event: { ...event.event, token: 'secret' } }).success).toBe(false);
  });
  it('Drizzle 表含数据库唯一约束，而非仅用内存 Map 去重', () => {
    const indexes = [agentSandboxExecutions, agentSandboxEvents, agentSandboxObjects, agentSkillPackages].flatMap(table => getTableConfig(table).indexes.filter(index => index.config.unique).map(index => index.config.name));
    expect(indexes).toEqual(expect.arrayContaining(['sandbox_run_operation', 'sandbox_event_source', 'sandbox_event_sequence', 'sandbox_output_key', 'skill_package_create_key']));
  });
});
