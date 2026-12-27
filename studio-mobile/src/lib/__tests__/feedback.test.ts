import { describe, expect, it, vi } from 'vitest';
import { ChannelClient, ChannelError, message, submissionUnknown } from '../channel';
import { checkSessionSelection } from '@agent-studio/contracts/legacy/agent/sandbox';

const fallback = '服务暂时不可用，请稍后再试～';
const diagnostic = 'HTTP 502 CHANNEL_UPSTREAM_UNAVAILABLE upstream timeout';
const id = 'a1234567-1234-1234-1234-123456789abc';

describe('手机对话错误提示', () => {
  it.each([new Error(diagnostic), new TypeError('Failed to fetch'), new SyntaxError('Unexpected token'),
    new ChannelError(502, 'UPSTREAM', diagnostic), new ChannelError(409, 'UNKNOWN', diagnostic),
    new ChannelError(400, 'constructor', diagnostic), null])('服务错误仅展示统一提示', cause => {
    expect(message(cause)).toBe(fallback);
  });

  it('访客及已登录用户的异常响应不会将上游文案带入界面', async () => {
    const transport = vi.fn()
      .mockResolvedValueOnce(Response.json({ code: 'UNKNOWN', message: diagnostic }, { status: 503 }))
      .mockResolvedValueOnce(Response.json({ accessToken: 'synthetic', expiresAt: '2099-01-01', presentation: {} }))
      .mockResolvedValueOnce(new Response(diagnostic, { status: 502 }));
    const client = new ChannelClient(transport, 'experience');
    await expect(client.guest(id)).rejects.toMatchObject({ message: fallback, status: 503 });
    await client.guest(crypto.randomUUID());
    const failure = await client.send({ input: 'test' }, 'single').catch(cause => cause);
    expect(message(failure)).toBe(fallback);
    expect(submissionUnknown(failure)).toBe(true);
    expect(transport).toHaveBeenCalledTimes(3);
  });

  it('仅在网关明确拒绝创建会话时恢复输入，不将其他 503 当作未投递', () => {
    const rejected = new ChannelError(503, 'GRANTED_REGISTRATION_UNAVAILABLE', diagnostic);
    expect(submissionUnknown(rejected)).toBe(false);
    expect(message(rejected)).toContain('未发送');
    expect(submissionUnknown(new ChannelError(503, 'UNKNOWN', diagnostic))).toBe(true);
    expect(submissionUnknown(new ChannelError(503, 'DELIVERY_RESULT_UNKNOWN', diagnostic))).toBe(true);
  });

  it.each([
    ['KNOWLEDGE_VERIFIED_MEMBER_REQUIRED', '知识库'],
    ['EXPERIENCE_ACCESS_MODE_CHANGED', '配置或授权已变更'],
    ['EXPERIENCE_AUDIENCE_DENIED', '打开方式'],
    ['UNKNOWN', '当前操作未获授权'],
  ])('403 根据业务原因提示，保留内部诊断信息 %s', (code, hint) => {
    const cause = new ChannelError(403, code, diagnostic);
    expect(message(cause)).toContain(hint);
    expect(message(cause)).not.toContain(code);
    expect(message(cause)).not.toContain(diagnostic);
    expect(cause.code).toBe(code);
  });

  it('权限、表单与附件校验使用面向用户的具体提示', () => {
    expect(message(new ChannelError(403, 'WORKSPACE_FORBIDDEN', diagnostic))).toContain('无权访问');
    expect(message(new ChannelError(401, 'CHANNEL_EXPIRED', diagnostic))).toContain('重新授权');
    expect(message(new ChannelError(400, 'INPUT_LENGTH', diagnostic))).toContain('32768');
    const files = Array.from({ length: 9 }, (_, i) => new File(['a'], i + '.txt'));
    let error: unknown;
    try { checkSessionSelection(files, false); } catch (cause) { error = cause; }
    expect(message(error)).toBe('每轮最多选择 8 个文件。');
  });
});
