import { expect, it } from 'vitest';
import { serviceUnavailable } from '@/shared/api/errorMessage';
import { conversationFailure, failureMessage } from '../lib/conversationFailure';
import type { AgentRunView } from '../types';

const failed: AgentRunView = {
  id: 'run', sessionId: 'session', applicationVersionId: 'version', input: '', status: 'failed',
  result: null, errorCode: null, safeMessage: null, lastSequence: '1', createdAt: '2026-12-23T00:00:00Z',
};

it.each([
  ['MODEL_RESPONSE_UNAVAILABLE_INPUT_TOKEN_LIMIT', '输入超过成员的 Token 上限', '最大输入 Token'],
  ['ROUTE_DECISION_FAILED', '成员或工具选择失败', '核对可用成员和工具权限'],
  ['ORCHESTRATION_FAILED', '任务编排', '生成计划或汇总结果'],
  ['TEAM_EXECUTION_TIMEOUT', '团队执行超时', '已执行的步骤'],
  ['RUNTIME_APPROVAL_TIMEOUT', '等待脚本审批超时', '本次脚本未执行'],
  ['RUNTIME_LOOP_STALLED', '任务没有进展', '停止重复调用'],
  ['RUNTIME_TOOL_TIMEOUT', '执行结果尚未确认', '避免重复操作'],
  ['RUNTIME_RUN_INTERRUPTED', '执行结果尚未确认', '核对执行记录'],
  ['RUNTIME_ACCEPTANCE_FAILED', '交付条件', '工具回执'],
  ['MODEL_RESPONSE_UNAVAILABLE_IDLE_TIMEOUT', '等待模型响应超时', '执行记录'],
  ['MODEL_RESPONSE_UNAVAILABLE_GATEWAY_BUSY', '模型网关繁忙', '限流'],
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
