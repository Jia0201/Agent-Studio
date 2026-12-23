// @vitest-environment jsdom
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { afterEach, expect, it, vi } from 'vitest';
import { api, ApiError, errorText } from '@/shared/api/client';
import { serviceUnavailable } from '@/shared/api/errorMessage';
import { StudioQueryError } from '../QueryFeedback';
import { ErrorMessage } from '../primitives';

afterEach(() => { vi.unstubAllGlobals(); });

it.each([
  ['操作未完成（INVALID_EXPERIENCE_QUERY）', 400],
  ['HTTP 502 Bad Gateway', 502],
  ['接口错误，状态码：500', 500],
  ['UNKNOWN_SERVICE_ERROR', 503],
  ['请求失败（503）', 503],
  ['请求出错：UPSTREAM_ERROR', 500],
  ['<html>无法连接</html>', 503],
] as const)('hides %s in API messages and preserves internal routing', async (message, status) => {
  vi.stubGlobal('fetch', async () => Response.json({ code: 'INTERNAL_FAILURE', message }, { status }));
  const error = await api('/example').catch((cause: unknown) => cause);
  expect(error).toBeInstanceOf(ApiError);
  expect(error).toMatchObject({ status, code: 'INTERNAL_FAILURE', message: serviceUnavailable });
  expect(errorText(error)).toBe('服务暂时不可用，请稍后再试～');
});

it('keeps validation, permissions and unknown write outcomes actionable', () => {
  expect(errorText(new ApiError('验证码错误，请重试', 400))).toBe('验证码错误，请重试');
  expect(errorText(new ApiError('FORBIDDEN', 403))).toContain('没有此操作权限');
  expect(errorText(new Error('提交结果未知，请先核对。'))).toContain('提交结果未知');
  expect(errorText(new TypeError('Failed to fetch'))).toBe(serviceUnavailable);
});

it('handles empty or invalid error bodies and older message-only responses', async () => {
  vi.stubGlobal('fetch', vi.fn()
    .mockResolvedValueOnce(new Response('Bad gateway', { status: 502 }))
    .mockResolvedValueOnce(Response.json(null, { status: 500 }))
    .mockResolvedValueOnce(Response.json({ message: '操作未完成（REVISION_CONFLICT）' }, { status: 409 })));
  await expect(api('/example')).rejects.toMatchObject({ status: 502, message: serviceUnavailable });
  await expect(api('/example')).rejects.toMatchObject({ status: 500, message: serviceUnavailable });
  await expect(api('/example')).rejects.toMatchObject({ status: 409, code: 'REVISION_CONFLICT', message: serviceUnavailable });
});

it('refresh is single-flight, keeps its label and is enabled after completion', async () => {
  const host = document.createElement('div');
  const root = createRoot(host);
  let finish!: () => void;
  const retry = vi.fn(() => new Promise<void>(resolve => { finish = resolve; }));
  try {
    await act(async () => root.render(<>
      <StudioQueryError error={new Error('操作未完成（INVALID_EXPERIENCE_QUERY）')} retry={retry} />
      <ErrorMessage message="请求失败（500）" />
    </>));
    expect(Array.from(host.querySelectorAll('[role=alert]'), el => el.textContent))
      .toEqual([serviceUnavailable, serviceUnavailable]);
    const button = host.querySelector('button')!;
    await act(async () => { button.click(); button.click(); });
    expect(retry).toHaveBeenCalledTimes(1);
    expect(button.disabled).toBe(true);
    expect(button.getAttribute('aria-busy')).toBe('true');
    expect(button.textContent).toBe('重新加载');
    await act(async () => finish());
    expect(button.disabled).toBe(false);
    expect(button.getAttribute('aria-busy')).toBe('false');
  } finally {
    await act(async () => root.unmount());
  }
});
