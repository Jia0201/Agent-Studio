import { describe, expect, it } from 'vitest';
import { createAgentExecutionGrant, verifyAgentExecutionGrant } from '../../packages/domain/agent-runtime-auth';

describe('Agent 执行授权', () => {
  it('只允许当前 Run、epoch 和执行身份使用，不接受其他运行或旧 epoch', () => {
    const key = 'test-only-control-key'.repeat(3);
    const grant = createAgentExecutionGrant(key, 'run-a', '1', 'execution-a');
    expect(verifyAgentExecutionGrant(grant, key, 'run-a', 1, 'execution-a')).toBe(true);
    expect(verifyAgentExecutionGrant(grant, key, 'run-b', 1, 'execution-a')).toBe(false);
    expect(verifyAgentExecutionGrant(grant, key, 'run-a', 2, 'execution-a')).toBe(false);
    expect(verifyAgentExecutionGrant(grant, key, 'run-a', 1, 'execution-b')).toBe(false);
    expect(verifyAgentExecutionGrant('invalid', key, 'run-a', 1, 'execution-a')).toBe(false);
  });
});
