import { describe, expect, it } from 'vitest';
import { parameterDefinitionSchema, submitSchema } from '@agent-studio/contracts/legacy';

describe('模型试调参数合同', () => {
  it('厂商默认提示独立于显式值，思考模式分别给出数值', () => {
    const definition = {
      key: 'temperature', label: '温度', support: 'supported', type: 'number',
      definitionVersion: 1, providerDefaultValue: 0, providerDefaultsByThinkingMode: { enabled: 0.6, disabled: 0.7 },
    };
    const parsed = parameterDefinitionSchema.parse(definition);
    expect(parsed.platformDefaultMode).toBe('provider-default');
    expect(parsed.platformDefaultValue).toBeUndefined();
    expect(parsed.providerDefaultValue).toBe(0);
    expect(parameterDefinitionSchema.safeParse({ ...definition, providerDefaultValue: false }).success).toBe(false);
    expect(parameterDefinitionSchema.safeParse({ ...definition, providerDefaultsByThinkingMode: { enabled: false } }).success).toBe(false);
  });

  it('新试用选择厂商默认，旧实验允许省略，拒绝未知来源', () => {
    const input = {
      idempotencyKey: 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', input: '测试',
      variants: [{ deploymentId: 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb', side: 'A' }],
    };
    expect(submitSchema.parse(input).parameterBase).toBeUndefined();
    expect(submitSchema.parse({ ...input, parameterBase: 'provider-default' }).parameterBase).toBe('provider-default');
    expect(submitSchema.safeParse({ ...input, parameterBase: 'unknown' }).success).toBe(false);
  });
});
