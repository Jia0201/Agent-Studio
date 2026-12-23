import { expect, it } from 'vitest';
import { serviceUnavailable } from '@/shared/api/errorMessage';
import { conversationFailure, failureMessage } from '../lib/conversationFailure';
import type { AgentRunView } from '../types';

const failed: AgentRunView = {
  id: 'run', sessionId: 'session', applicationVersionId: 'version', input: '', status: 'failed',
  result: null, errorCode: null, safeMessage: null, lastSequence: '1', createdAt: '2026-12-23T00:00:00Z',
};

it.each([
  ['ROUTE_DECISION_FAILED', '决策模型', '成员或工具选择'],
  ['ORCHESTRATION_FAILED', '任务编排', '生成计划或汇总结果'],
  ['TEAM_EXECUTION_TIMEOUT', '团队执行超时', '已执行的步骤'],
  ['RUNTIME_CONTEXT_LIMIT', '上下文限制', '新建会话'],
])('按 %s 显示失败环节和排查建议，兼容嵌套和包装的错误码', (code, title, action) => {
  const result = conversationFailure({ ...failed, errorCode: code, safeMessage: '上游异常原文' });
  expect(result?.title).toContain(title);
  expect(result?.action).toContain(action);
  expect(JSON.stringify(result)).not.toContain(code);
  expect(JSON.stringify(result)).not.toContain('上游异常原文');
  expect(conversationFailure({ ...failed, error: { code, stage: 'internal', safeMessage: '', retryable: false } })).toEqual(result);
  expect(conversationFailure({ ...failed, errorCode: 'turn_failed', safeMessage: code })).toEqual(result);
});

it('优先提示未知执行结果，不把相似错误或成功会话误判为决策失败', () => {
  const decision = { ...failed, errorCode: 'ROUTE_DECISION_FAILED' };
  expect(conversationFailure({ ...decision, status: 'unknown' })?.title).toContain('执行结果未知');
  expect(conversationFailure({ ...decision, safeMessage: 'TOOL_RESULT_UNKNOWN' })?.title).toContain('工具执行结果未知');
  expect(conversationFailure({ ...failed, errorCode: 'OTHER_ROUTE_DECISION_FAILED' })?.title).toBe(serviceUnavailable);
  expect(conversationFailure({ ...failed, status: 'succeeded', safeMessage: decision.errorCode })).toBeUndefined();
});

it.each(['SANDBOX_EXECUTION_FAILED','MODEL_RESPONSE_UNAVAILABLE','UNRECOGNIZED'])(
  '泛化异常 %s 沿用平台提示，不推断失败位置', code => {
    const result = conversationFailure({...failed, errorCode:'turn_failed', safeMessage:code});
    expect(failureMessage(result!)).toBe(serviceUnavailable);
  },
);
