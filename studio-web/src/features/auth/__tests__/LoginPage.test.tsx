// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '@/shared/api/client';
import { LoginPage } from '../LoginPage';

vi.mock('@/shared/api/client', () => ({ api: vi.fn(), errorText: (e: Error) => e.message }));

const request = vi.mocked(api);
const captcha = (id: string) => ({ challengeId: id, image: '/' + id + '.png', expiresIn: 5 });
let host: HTMLDivElement, root: Root;
let now: number;

const input = (name: string) => host.querySelector<HTMLInputElement>(`input[name="${name}"]`)!;
function change(name: string, value: string) {
  const field = input(name);
  Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(field, value);
  field.dispatchEvent(new Event('input', { bubbles: true }));
}
function mouse(type: string) {
  window.dispatchEvent(new MouseEvent(type));
}
function submit() {
  host.querySelector('form')!.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
}

beforeEach(async () => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  now = Date.now();
  vi.spyOn(Date, 'now').mockImplementation(() => now);
  request.mockReset().mockResolvedValueOnce(captcha('first')).mockResolvedValue(captcha('next'));
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  await act(async () => root.render(<LoginPage onLogin={vi.fn()} />));
});

afterEach(async () => {
  await act(async () => root.unmount());
  host.remove();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

describe('登录页的验证码过期处理', () => {
  it.each(['mousemove', 'mousedown', 'click', 'wheel'])('%s 在有效期结束后只换一张', async (event) => {
    now += 4999;
    await act(async () => mouse(event));
    expect(request).toHaveBeenCalledTimes(1);
    now += 1;
    await act(async () => {
      mouse(event);
      mouse('mousemove');
      mouse('click');
    });
    await act(async () => mouse(event));
    expect(request.mock.calls.map(([url]) => url)).toEqual(['/auth/captcha', '/auth/captcha']);
    expect(host.querySelector('img[alt="图形验证码图片"]')?.getAttribute('src')).toBe('/next.png');
  });

  it('闲置不轮询，换图只清空验证码，登录使用新编号', async () => {
    await act(async () => {
      change('phone', '10000000000');
      change('password', 'example-only');
      change('captcha', 'old');
    });
    now += 600000;
    expect(request).toHaveBeenCalledTimes(1);
    await act(async () => mouse('mousemove'));
    expect(input('captcha').value).toBe('');
    expect(input('phone').value).toBe('10000000000');
    expect(input('password').value).toBe('example-only');
    await act(async () => { change('captcha', 'new'); submit(); });
    const [path, options] = request.mock.calls[2];
    expect(path).toBe('/auth/login/password');
    expect(JSON.parse(String(options?.body))).toMatchObject({ captcha: 'new', challengeId: 'next' });
  });

  it('手动刷新不会在按下和点击时重复请求', async () => {
    now += 5000;
    const button = host.querySelector<HTMLButtonElement>('.captcha')!;
    await act(async () => { button.dispatchEvent(new MouseEvent('mousedown', { bubbles: true })); });
    await act(async () => button.click());
    expect(request).toHaveBeenCalledTimes(2);
  });

  it('缺少有效期时沿用两分钟，不会随每次鼠标移动重新取图', async () => {
    request.mockResolvedValueOnce({ challengeId: 'legacy', image: '/legacy.png' });
    await act(async () => host.querySelector<HTMLButtonElement>('.refresh-link')!.click());
    now += 119999;
    await act(async () => mouse('mousemove'));
    expect(request).toHaveBeenCalledTimes(2);
    now += 1;
    await act(async () => mouse('mousemove'));
    expect(request).toHaveBeenCalledTimes(3);
  });

  it('回车提交过期验证码只触发换图', async () => {
    now += 5000;
    await act(async () => submit());
    expect(request.mock.calls.map(([url]) => url)).toEqual(['/auth/captcha', '/auth/captcha']);
  });

  it('登录正在处理时不更换验证码，失败后只刷新一次', async () => {
    let rejectLogin!: (error: Error) => void;
    request.mockReturnValueOnce(new Promise((_, reject) => { rejectLogin = reject; }));
    await act(async () => submit());
    now += 5000;
    await act(async () => mouse('mousemove'));
    expect(request).toHaveBeenCalledTimes(2);
    await act(async () => rejectLogin(new Error('登录失败')));
    expect(request.mock.calls.map(([url]) => url)).toEqual(['/auth/captcha', '/auth/login/password', '/auth/captcha']);
    expect(host.textContent).toContain('登录失败');
  });

  it('自动刷新失败不随鼠标操作重试，保留手动重试入口', async () => {
    request.mockRejectedValueOnce(new Error('暂时无法取图'));
    now += 5000;
    await act(async () => mouse('mousemove'));
    await act(async () => mouse('mousemove'));
    expect(request).toHaveBeenCalledTimes(2);
    expect(host.textContent).toContain('暂时无法取图');
    await act(async () => host.querySelector<HTMLButtonElement>('.refresh-link')!.click());
    expect(request).toHaveBeenCalledTimes(3);
    expect(host.textContent).not.toContain('暂时无法取图');
  });
});
