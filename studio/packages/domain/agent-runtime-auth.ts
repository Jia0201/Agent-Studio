import { createHmac, timingSafeEqual } from 'node:crypto';

/** 仅用于一个已持久化执行身份；权限和租约仍须每次在数据库复核。 */
export function createAgentExecutionGrant(key: string, runId: string, leaseEpoch: number | string, runtimeExecutionKey: string): string {
  if (key.length < 32) throw new Error('Agent 控制面授权密钥未配置');
  return createHmac('sha256', key).update(JSON.stringify(['agent-execution/0.1.0', runId, String(leaseEpoch), runtimeExecutionKey])).digest('hex');
}

export function verifyAgentExecutionGrant(token: string, key: string, runId: string, leaseEpoch: number | string, runtimeExecutionKey: string): boolean {
  if (key.length < 32 || !/^[a-f0-9]{64}$/.test(token)) return false;
  return timingSafeEqual(Buffer.from(token, 'hex'), Buffer.from(createAgentExecutionGrant(key, runId, leaseEpoch, runtimeExecutionKey), 'hex'));
}
