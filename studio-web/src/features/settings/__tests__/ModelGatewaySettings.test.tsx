// @vitest-environment jsdom
import { readFileSync } from 'node:fs';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { StudioSettings } from '../StudioSettings';
import { validateGateway, type Gateway } from '../modelGatewayPolicy';

const { valid } = JSON.parse(readFileSync('../studio-contracts/fixtures/model-gateway.json', 'utf8')) as {
  valid: Gateway;
};
const request = vi.fn<typeof fetch>();
let client: QueryClient;
let host: HTMLDivElement;
let root: Root;
const button = (label: string) => [...host.querySelectorAll('button')].find(b => b.textContent?.trim() === label);

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('fetch', request);
  history.replaceState(null, '', '/settings?tab=model-gateway');
  client = new QueryClient({ defaultOptions: { queries: { staleTime: Infinity, retry: false } } });
  client.setQueryData(['actor'], { userId: 'admin', workspaceId: 'space-a', role: 'admin' });
  client.setQueryData(['studio-contexts', 'admin', 'space-a'], { platformAdmin: true, currentWorkspaceId: 'space-a' });
  client.setQueryData(['me', 'admin', 'space-a'], { displayName: '测试账号', workspace: { name: '测试空间' } });
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
});

afterEach(async () => {
  await act(async () => root.unmount());
  client.clear();
  host.remove();
  request.mockReset();
  vi.unstubAllGlobals();
  history.replaceState(null, '', '/');
});

async function settle(action: () => void) {
  await act(async () => { action(); });
  await act(async () => { await new Promise(resolve => setTimeout(resolve, 10)); });
}

const mount = () => settle(() => root.render(<QueryClientProvider client={client}>
  <StudioSettings/>
</QueryClientProvider>));

function change(value: string, key = 'rpm') {
  const input = host.querySelector<HTMLInputElement>('#gateway-' + key)!;
  Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(input, value);
  input.dispatchEvent(new Event('input', { bubbles: true }));
}

it('空间管理员无平台权限时隐藏网关且不发请求', async () => {
  client.setQueryData(['studio-contexts', 'admin', 'space-a'], { platformAdmin: false, currentWorkspaceId: 'space-a' });
  await mount();
  expect(button('模型网关')).toBeUndefined();
  expect(request).not.toHaveBeenCalled();
});

it('默认每秒 100、每分钟 1000、并发 50，禁止用零或超出上限的值保存', async () => {
  request.mockResolvedValueOnce(Response.json(valid));
  await mount();
  const limits = [['rps', '100', '100'], ['rpm', '1000', '1000'], ['concurrency', '50', '100']] as const;
  for (const [key, initial, max] of limits) {
    const input = host.querySelector<HTMLInputElement>('#gateway-' + key)!;
    expect(input.value).toBe(initial);
    expect(input.max).toBe(max);
    for (const invalid of ['0', String(Number(max) + 1)]) {
      await settle(() => change(invalid, key));
      expect(input.getAttribute('aria-invalid')).toBe('true');
      expect(button('保存策略')?.disabled).toBe(true);
    }
    await settle(() => change(initial, key));
  }
  expect(request).toHaveBeenCalledTimes(1);
});

it('秒限额、并发与超时一同保存，保留已有分钟限额', async () => {
  const policy = { ...valid.policy, rpm: 100 };
  const next = { ...policy, rps: 50, concurrency: 8, timeoutSeconds: 30 };
  request.mockResolvedValueOnce(Response.json({ ...valid, policy }))
    .mockResolvedValueOnce(Response.json({ ...valid, policy: { ...next, revision: 1 } }));
  await mount();
  expect(host.textContent).toContain('每秒请求上限');
  expect(host.textContent).toContain('达到任一上限时，网关会拒绝新请求');
  for (const value of ['', '1.5', '-1', '101']) {
    await settle(() => change(value, 'rps'));
    expect(button('保存策略')?.disabled).toBe(true);
    expect(host.querySelector('#gateway-rps')?.getAttribute('aria-invalid')).toBe('true');
  }
  await settle(() => change('50', 'rps'));
  await settle(() => change('8', 'concurrency'));
  await settle(() => change('30', 'timeoutSeconds'));
  await settle(() => button('保存策略')!.click());
  expect(JSON.parse(String(request.mock.calls[1]?.[1]?.body))).toEqual(next);
  expect(host.textContent).toContain('策略已保存');
});

it('旧平台允许读取和保存原有策略，缺少秒限额的回执无法确认新版修改', async () => {
  const legacy = { ...valid.policy, rpm: 0, concurrency: 64 };
  delete legacy.rps;
  const saved = { ...valid, policy: { ...legacy, revision: 1, rpm: 40 } };
  request.mockResolvedValueOnce(Response.json({ ...valid, policy: legacy }))
    .mockResolvedValueOnce(Response.json(saved));
  await mount();
  expect(host.querySelector<HTMLInputElement>('#gateway-rps')?.disabled).toBe(true);
  expect(host.textContent).toContain('升级模型网关后可设置');
  expect(host.querySelector('#gateway-rpm')?.getAttribute('aria-invalid')).toBe('true');
  await settle(() => change('40'));
  await settle(() => button('保存策略')!.click());
  expect(JSON.parse(String(request.mock.calls[1]?.[1]?.body))).toEqual({ ...legacy, rpm: 40 });
  expect(host.textContent).toContain('策略已保存');
  expect(() => validateGateway(saved, { ...legacy, rps: 50, rpm: 40 })).toThrow();
});

it('校验策略并仅在收到匹配的新修订后确认保存', async () => {
  request.mockResolvedValueOnce(Response.json(valid))
    .mockResolvedValueOnce(Response.json({ ...valid, policy: { ...valid.policy, revision: 1, rpm: 12 } }));
  await mount();
  expect(button('模型网关')?.getAttribute('aria-pressed')).toBe('true');
  expect(host.textContent).toContain('4.44%');
  expect(host.textContent).toContain('9 次请求未报告用量');
  expect(button('保存策略')?.disabled).toBe(true);
  await settle(() => change('-3'));
  expect(host.querySelector('[role="alert"]')?.textContent).toContain('整数');
  expect(button('保存策略')?.disabled).toBe(true);
  await settle(() => change('12'));
  await settle(() => button('保存策略')!.click());
  expect(request).toHaveBeenCalledTimes(2);
  const [path, init] = request.mock.calls[1]!;
  expect(path).toBe('/api/settings/model-gateway');
  expect(init?.method).toBe('PUT');
  expect(JSON.parse(String(init?.body))).toEqual({ ...valid.policy, rpm: 12 });
  expect(new Headers(init?.headers).get('Idempotency-Key')).toMatch(/^[0-9a-f-]{36}$/);
  expect(host.textContent).toContain('策略已保存');
  expect(button('保存策略')?.disabled).toBe(true);
});

it('冲突保留输入，既不自动重试也不显示原始报错', async () => {
  request.mockResolvedValueOnce(Response.json(valid))
    .mockResolvedValueOnce(Response.json({ code: 'MODEL_GATEWAY_CONFLICT', message: 'private-body' }, { status: 409 }));
  await mount();
  await settle(() => change('22'));
  await settle(() => button('保存策略')!.click());
  expect(host.querySelector<HTMLInputElement>('#gateway-rpm')?.value).toBe('22');
  expect(host.textContent).toContain('策略已被更新');
  expect(host.textContent).not.toContain('private-body');
  expect(request).toHaveBeenCalledTimes(2);
  expect(window.dispatchEvent(new Event('beforeunload', { cancelable: true }))).toBe(false);
});

it('快速切换空间后取消旧请求，权限错误隐藏数据', async () => {
  let resolve!: (response: Response) => void;
  request.mockReturnValueOnce(new Promise<Response>(done => { resolve = done; }))
    .mockResolvedValueOnce(Response.json({ code: 'PLATFORM_ADMIN_REQUIRED' }, { status: 403 }));
  await mount();
  client.setQueryData(['actor'], { userId: 'admin', workspaceId: 'space-b', role: 'admin' });
  client.setQueryData(['studio-contexts', 'admin', 'space-b'], { platformAdmin: true, currentWorkspaceId: 'space-b' });
  await mount();
  expect(request.mock.calls[0]![1]?.signal?.aborted).toBe(true);
  await settle(() => resolve(Response.json(valid)));
  expect(host.textContent).toContain('只有平台管理员');
  expect(host.querySelector('input')).toBeNull();
});

it('拒绝带未知字段或不一致的用量与保存结果', () => {
  expect(() => validateGateway({ ...valid, metrics: { ...valid.metrics, reported: 99 } })).toThrow();
  expect(() => validateGateway({ ...valid, policy: { ...valid.policy, url: 'invalid' } } as Gateway)).toThrow();
  expect(() => validateGateway(valid, valid.policy)).toThrow();
});

it('保存结果未知时先回读，核对失败保留输入且不换键重发', async () => {
  request.mockResolvedValueOnce(Response.json(valid))
    .mockRejectedValueOnce(new Error('private-body'))
    .mockResolvedValueOnce(Response.json({}, { status: 503 }))
    .mockResolvedValueOnce(Response.json({ ...valid, policy: { ...valid.policy, revision: 1, rpm: 23 } }));
  await mount();
  expect(button('刷新')).toBeUndefined();
  expect(button('核对策略')).toBeUndefined();
  await settle(() => change('23'));
  await settle(() => button('保存策略')!.click());
  expect(button('保存策略')?.disabled).toBe(true);
  expect(host.textContent).not.toContain('private-body');
  await settle(() => button('核对策略')!.click());
  expect(host.querySelector<HTMLInputElement>('#gateway-rpm')?.value).toBe('23');
  expect(button('保存策略')?.disabled).toBe(true);
  await settle(() => button('核对策略')!.click());
  expect(host.querySelector<HTMLInputElement>('#gateway-rpm')?.value).toBe('23');
  expect(button('保存策略')?.disabled).toBe(true);
  expect(window.dispatchEvent(new Event('beforeunload', { cancelable: true }))).toBe(true);
  expect(request.mock.calls.map(([, init]) => init?.method ?? 'GET')).toEqual(['GET', 'PUT', 'GET', 'GET']);
});

it('保存时管理员权限被撤销，立即隐藏策略与统计并清理缓存', async () => {
  request.mockResolvedValueOnce(Response.json(valid))
    .mockResolvedValueOnce(Response.json({ code: 'PLATFORM_ADMIN_REQUIRED' }, { status: 403 }));
  await mount();
  await settle(() => change('15'));
  await settle(() => button('保存策略')!.click());
  expect(host.textContent).toContain('只有平台管理员');
  expect(host.textContent).not.toContain('累计调用');
  expect(host.querySelector('#gateway-rpm')).toBeNull();
  expect(client.getQueryData(['settings', 'model-gateway', 'admin', 'space-a'])).toBeUndefined();
});

it('回读确认未更新后，手动重试相同请求复用原幂等键', async () => {
  const result = { ...valid, policy: { ...valid.policy, revision: 1, rpm: 18 } };
  request.mockResolvedValueOnce(Response.json(valid)).mockResolvedValueOnce(Response.json({}, { status: 503 }))
    .mockResolvedValueOnce(Response.json(valid)).mockResolvedValueOnce(Response.json(result));
  await mount();
  await settle(() => change('18'));
  await settle(() => button('保存策略')!.click());
  await settle(() => button('核对策略')!.click());
  expect(button('保存策略')?.disabled).toBe(false);
  await settle(() => button('保存策略')!.click());
  const keys = request.mock.calls.filter(([, init]) => init?.method === 'PUT')
    .map(([, init]) => new Headers(init?.headers).get('Idempotency-Key'));
  expect(keys).toHaveLength(2);
  expect(keys[0]).toBeTruthy();
  expect(keys[1]).toBe(keys[0]);
  expect(host.textContent).toContain('策略已保存');
});

it('冲突回读保留编辑值并采用服务端未编辑字段，不覆盖其他管理员的并发修改', async () => {
  const latest = { ...valid.policy, revision: 1, concurrency: 32 };
  request.mockResolvedValueOnce(Response.json(valid)).mockResolvedValueOnce(Response.json({}, { status: 409 }))
    .mockResolvedValueOnce(Response.json({ ...valid, policy: latest }))
    .mockResolvedValueOnce(Response.json({ ...valid, policy: { ...latest, revision: 2, rpm: 21 } }));
  await mount();
  await settle(() => change('21'));
  await settle(() => button('保存策略')!.click());
  await settle(() => button('核对策略')!.click());
  expect(host.querySelector<HTMLInputElement>('#gateway-rpm')?.value).toBe('21');
  expect(host.querySelector<HTMLInputElement>('#gateway-concurrency')?.value).toBe('32');
  await settle(() => button('保存策略')!.click());
  expect(JSON.parse(String(request.mock.calls[3]?.[1]?.body))).toEqual({ ...latest, rpm: 21 });
});
