import { describe, expect, it } from 'vitest';
import { agentDraftDefinitionSchema } from '../../packages/contracts/agent/applications';
import { initialAgentDraft } from '../../packages/domain/agent-applications';
import { legacyParameterDefinitions, resolveParameterSettings } from '../../packages/domain/parameter-settings';
import { serializeChatParameters } from '../../packages/model-executor';
import type { DeploymentInput } from '../../packages/contracts';

const draft = () => initialAgentDraft({ name: '成员参数验证', goal: '检查每个成员的冻结请求', kind: 'multi', templateKey: 'supervisor' });
describe('新版成员参数和授权合同', () => {
  it('参数0与厂商默认保留，两个成员不共用覆盖', () => {
    const value = draft(); value.members[0].parameterSettings = { temperature: { mode: 'custom', value: 0 }, top_p: { mode: 'provider-default' } };
    const parsed = agentDraftDefinitionSchema.parse(value);
    expect(parsed.members[0].parameterSettings?.temperature).toEqual({ mode: 'custom', value: 0 });
    expect(parsed.members[1].parameterSettings).toBeUndefined();
  });
  it('默认主从显式授权执行成员，不允许自环、未知目标或子成员再委派', () => {
    expect(draft().members[0].allowTargets).toEqual(['worker']);
    for (const targets of [['coordinator'], ['missing'], ['worker', 'worker']]) { const value = draft(); value.members[0].allowTargets = targets; expect(agentDraftDefinitionSchema.safeParse(value).success).toBe(false); }
    const value = draft(); value.members[1].allowTargets = ['coordinator']; expect(agentDraftDefinitionSchema.safeParse(value).success).toBe(false);
  });
  it('上下文边界与锁定框架一致；保存参数不能注入第二份系统提示词', () => {
    const value = draft(); value.members[0].contextPolicy = { triggerRatio: .9, reserveRatio: .5, toolResultLimit: 1000 };
    expect(agentDraftDefinitionSchema.safeParse(value).success).toBe(true);
    value.members[0].contextPolicy.triggerRatio = .95; expect(agentDraftDefinitionSchema.safeParse(value).success).toBe(false);
    delete value.members[0].contextPolicy; value.members[0].parameterSettings = { system: { mode: 'custom', value: '重复提示词' } };
    expect(agentDraftDefinitionSchema.safeParse(value).success).toBe(false);
  });
  it('成员0值覆盖个人默认，厂商默认确实从上游请求省略', () => {
    const config = { parameters: { temperature: .8 }, capabilities: { operations: ['chat'], parameters: ['system', 'temperature', 'top_p'] } } as DeploymentInput;
    const resolved = resolveParameterSettings(legacyParameterDefinitions(config, 'chat'), { temperature: { mode: 'custom', value: .6 }, top_p: { mode: 'custom', value: .9 } }, { system: { mode: 'custom', value: '只回答参数测试' }, temperature: { mode: 'custom', value: 0 }, top_p: { mode: 'provider-default' } });
    expect(resolved.parameters.system).toBe('只回答参数测试');
    expect(serializeChatParameters(resolved.parameters)).toEqual({ temperature: 0 });
    expect(resolved.omittedParameters).toContain('top_p');
  });
});
