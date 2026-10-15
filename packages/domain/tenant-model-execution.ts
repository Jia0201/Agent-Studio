import type { Status } from '../contracts/index';
import { AppError } from './security';

export const modelTerminalStatuses: readonly Status[] = ['succeeded', 'failed', 'cancelled', 'interrupted', 'submitting_unknown'];
export const isExecutionScopeRevoked = (error: unknown) => error instanceof AppError && error.code === 'EXECUTION_SCOPE_REVOKED';

/** 撤权不是用户取消。已开始的收费请求结果不能推断，也不能通过失败自动重试。 */
export function modelScopeRevocation(attempt: { status: Status; startedAt: Date | null; providerJobId: string | null }) {
  const mayHaveSubmitted = attempt.startedAt !== null || attempt.providerJobId !== null || ['submitting', 'running', 'submitted'].includes(attempt.status);
  return {
    status: (mayHaveSubmitted ? 'submitting_unknown' : 'failed') as Status,
    error: mayHaveSubmitted
      ? 'EXECUTION_SCOPE_REVOKED：账号已失去租户或空间资格，已停止本地处理；上游结果未确认，不代表上游已取消，禁止自动重新生成'
      : 'EXECUTION_SCOPE_REVOKED：账号已失去租户或空间资格，未提交模型请求',
  };
}
