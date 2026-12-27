// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { parameterDefinitionSchema, type ParameterSettings } from '@agent-studio/contracts/legacy';
import { api, ApiError } from '@/shared/api/client';
import type { AgentDraftMember } from '../types';
import { MemberParameters } from '../components/MemberParameters';

vi.mock('@/shared/api/client', async (importOriginal) => ({
  ...await importOriginal<typeof import('@/shared/api/client')>(),
  api: vi.fn(),
}));

const member: AgentDraftMember = {
  key: 'main', name: '咨询助手', role: 'assistant', systemPrompt: '提供帮助',
  deploymentId: '11111111-1111-4111-8111-111111111111', skillVersionIds: [], mcpConnectionIds: [],
};
const temperature = parameterDefinitionSchema.parse({
  key: 'temperature', label: '温度', definitionVersion: 1,
  support: 'supported', type: 'number', min: 0, max: 2, step: 0.1,
});
const effort = parameterDefinitionSchema.parse({
  key: 'reasoning_effort', label: '思考强度', definitionVersion: 1,
  support: 'supported', type: 'enum', options: ['low', 'high'],
});
const data = {
  deploymentId: member.deploymentId, operation: 'chat', definitions: [temperature, effort],
  personalDefaults: { reasoning_effort: { mode: 'custom', value: 'low' } },
};
const sampling = {
  ...data,
  definitions: [
    temperature,
    { key: 'max_tokens', type: 'integer', support: 'supported', min: 1, max: 4096, advanced: true },
    { key: 'top_p', type: 'number', support: 'supported', min: 0, exclusiveMin: true, max: 1, step: 0.01 },
    { key: 'top_k', type: 'integer', support: 'supported', min: 0, max: 100, advanced: true },
  ],
  resolvedParameters: { temperature: 0.6 },
};

let root: Root;
let host: HTMLDivElement;
let client: QueryClient;
const change = vi.fn();
const chooseModel = vi.fn();

async function render(settings?: ParameterSettings, deploymentId = member.deploymentId,
  options: { defaultId?: string; contextWindow?: number; maxInputTokens?: number; key?: string } = {}) {
  await act(async () => root.render(
    <QueryClientProvider client={client}>
      <MemberParameters key={options.key} defaultId={options.defaultId} contextWindow={options.contextWindow}
        member={{ ...member, key: options.key ?? member.key, deploymentId, parameterSettings: settings,
          maxInputTokens: options.maxInputTokens }}
        change={change} onChooseModel={chooseModel} onSave={vi.fn()} saving={false} hideSave />
    </QueryClientProvider>,
  ));
  await act(async () => {
    await vi.waitFor(() => expect(client.isFetching()).toBe(0));
    await new Promise(resolve => setTimeout(resolve, 0));
  });
}

function input(id: string) {
  return host.querySelector<HTMLInputElement>('#member-' + id)!;
}

function edit(id: string, value: string) {
  const field = input(id);
  act(() => {
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(field, value);
    field.dispatchEvent(new Event('input', { bubbles: true }));
  });
}

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  host = document.createElement('div');
  root = createRoot(host);
  client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  vi.mocked(api).mockReset().mockResolvedValue(data);
  change.mockReset();
  chooseModel.mockReset();
});

afterEach(() => {
  act(() => root.unmount());
  client.clear();
  vi.unstubAllGlobals();
});

describe('Agent 编排模型参数', () => {
  it('未选择模型不发请求，选中后只开放 Agent 能保存的参数，不写入未填写的值或个人默认', async () => {
    await render(undefined, null);
    expect(api).not.toHaveBeenCalled();
    await render();
    expect(api).toHaveBeenCalledWith('/deployments/' + member.deploymentId + '/parameter-settings?operation=chat',
      expect.objectContaining({ signal: expect.any(AbortSignal) }));
    expect(host.querySelector<HTMLInputElement>('[aria-label="温度数值"]')?.value).toBe('');
    expect(host.querySelector('[aria-label="思考强度来源"]')).toBeNull();
    expect(host.querySelectorAll('input[type=number]')).toHaveLength(5);
    expect(host.querySelector('details, [role=slider]')).toBeNull();
    expect(host.textContent).not.toMatch(/思考强度|未开放参数/);
    expect(input('top-k').disabled).toBe(true);
    expect(input('top-k').placeholder).toContain('不支持');
    expect(host.querySelector('[role="alert"]')).toBeNull();
    expect(host.textContent).not.toContain('未填写的自定义项');
    expect(change).not.toHaveBeenCalled();
  });

  it('默认模型与显式选择共用短期能力缓存，切换成员不沿用上一个成员的数值', async () => {
    vi.mocked(api).mockResolvedValue(sampling);
    const defaultId = member.deploymentId!;
    await render({ top_k: { mode: 'custom', value: 0 } }, null,
      { defaultId, key: 'main', maxInputTokens: 8192, contextWindow: 32768 });
    expect(api).toHaveBeenCalledWith('/deployments/' + defaultId + '/parameter-settings?operation=chat',
      expect.objectContaining({ signal: expect.any(AbortSignal) }));
    expect(input('max-input-tokens').max).toBe('32768');
    expect(input('max-input-tokens').value).toBe('8192');
    expect(input('top-k').value).toBe('0');
    expect(input('max-tokens').max).toBe('4096');
    expect(input('top-p').min).toBe('0.01');
    expect(input('top-p').step).toBe('0.01');
    await render({ temperature: { mode: 'inherit' } }, defaultId, { defaultId: 'other', key: 'worker' });
    expect(api).toHaveBeenCalledTimes(1);
    expect(input('max-input-tokens').value).toBe('');
    expect(input('top-k').value).toBe('');
    expect(input('temperature').value).toBe('');
    expect(change).not.toHaveBeenCalled();
  });

  it('输入上限独立保存，输出及采样使用原生键名，清空仅删除当前覆盖值', async () => {
    vi.mocked(api).mockResolvedValue(sampling);
    const settings: ParameterSettings = { temperature: { mode: 'custom', value: 0 }, top_p: { mode: 'inherit' } };
    await render(settings);
    expect(input('max-input-tokens').min).toBe('1');
    expect(input('max-input-tokens').max).toBe('2147483647');
    edit('max-input-tokens', '8192');
    expect(change).toHaveBeenLastCalledWith({ maxInputTokens: 8192 });
    edit('max-tokens', '128');
    expect(change).toHaveBeenLastCalledWith({ parameterSettings: { ...settings, max_tokens: { mode: 'custom', value: 128 } } });
    edit('top-k', '0');
    expect(change).toHaveBeenLastCalledWith({ parameterSettings: { ...settings, top_k: { mode: 'custom', value: 0 } } });
    edit('top-p', '0.95');
    expect(change).toHaveBeenLastCalledWith({ parameterSettings: { ...settings, top_p: { mode: 'custom', value: 0.95 } } });
    edit('temperature', '');
    expect(change).toHaveBeenLastCalledWith({ parameterSettings: { top_p: { mode: 'inherit' } } });
    await render(settings, member.deploymentId, { maxInputTokens: 8192 });
    edit('max-input-tokens', '');
    expect(change).toHaveBeenLastCalledWith({ maxInputTokens: undefined });
    act(() => host.querySelector<HTMLButtonElement>('.parameter-actions button')!.click());
    expect(change).toHaveBeenLastCalledWith({ maxInputTokens: undefined, parameterSettings: {} });
  });

  it('禁用与当前生效选项冲突的参数，只清理旧的不兼容覆盖值', async () => {
    const disabledWhen = [{ key: 'reasoning_effort', equals: 'low', reason: '参数冲突' }];
    vi.mocked(api).mockResolvedValueOnce({ ...data, resolvedParameters: { reasoning_effort: 'low' },
      definitions: [{ ...temperature, disabledWhen }, effort,
        { key: 'top_k', type: 'integer', support: 'unverified' },
        { key: 'top_p', type: 'number', support: 'supported', disabledReason: '当前模式不可用' }] });
    await render({ temperature: { mode: 'custom', value: 0 } });
    expect(input('temperature').disabled).toBe(true);
    expect(input('top-p').disabled).toBe(true);
    expect(input('top-k').disabled).toBe(true);
    expect(host.textContent).toContain('参数冲突');
    expect(host.textContent).toContain('当前模式不可用');
    act(() => host.querySelector<HTMLButtonElement>('[role=alert] button')!.click());
    expect(change).toHaveBeenCalledWith({ parameterSettings: {} });
  });

  it('成员输入上限超过模型窗口时在原位提示，保留未提交的数值', async () => {
    await render(undefined, member.deploymentId, { contextWindow: 8192, maxInputTokens: 16384 });
    const field = input('max-input-tokens');
    expect(field.value).toBe('16384');
    expect(field.getAttribute('aria-invalid')).toBe('true');
    expect(field.parentElement?.querySelector('[role=alert]')?.textContent).toContain('8192');
    expect(change).not.toHaveBeenCalled();
  });

  it('切换模型时中止旧请求，迟到的响应不会替换当前成员的能力和参数', async () => {
    let finish!: (result: typeof data) => void;
    vi.mocked(api).mockReturnValueOnce(new Promise<typeof data>(resolve => { finish = resolve; }));
    await act(async () => root.render(
      <QueryClientProvider client={client}>
        <MemberParameters member={member} change={change} onSave={vi.fn()} saving={false} hideSave/>
      </QueryClientProvider>,
    ));
    const signal = vi.mocked(api).mock.calls[0][1]?.signal;
    const other = '22222222-2222-4222-8222-222222222222';
    vi.mocked(api).mockResolvedValueOnce({ ...sampling, deploymentId: other });
    await render({ top_k: { mode: 'custom', value: 5 } }, other, { key: 'worker' });
    expect(signal?.aborted).toBe(true);
    await act(async () => finish(data));
    expect(input('top-k').disabled).toBe(false);
    expect(input('top-k').value).toBe('5');
    expect(change).not.toHaveBeenCalled();
  });

  it('旧设置只移除不兼容项，保留合法的零及继承项', async () => {
    const keep: ParameterSettings = { temperature: { mode: 'custom', value: 0 }, top_k: { mode: 'inherit' } };
    await render({ ...keep, reasoning_effort: { mode: 'custom', value: 'high' } });
    const warning = host.querySelector('[role=alert]')!;
    expect(warning.textContent).toContain('思考强度');
    expect(warning.textContent).not.toContain('Top-k');
    expect(host.querySelector<HTMLInputElement>('[aria-label="温度数值"]')?.value).toBe('0');
    expect(change).not.toHaveBeenCalled();
    act(() => warning.querySelector('button')!.click());
    expect(change).toHaveBeenCalledWith({ parameterSettings: keep });
  });

  it('没有可编辑参数仍可处理旧值，false 不当作缺省', async () => {
    vi.mocked(api).mockResolvedValueOnce({ ...data, definitions: [effort] });
    await render({ thinking_mode: { mode: 'custom', value: false } });
    expect(host.querySelector('[role=alert]')?.textContent).toContain('思考模式');
    act(() => host.querySelector<HTMLButtonElement>('[role=alert] button')!.click());
    expect(change).toHaveBeenCalledWith({ parameterSettings: {} });
  });

  it('模型广场个人偏好不会禁用 Agent 未继承的参数，恢复默认只清理本成员', async () => {
    const disabledWhen = [{ key: 'reasoning_effort', equals: 'low', reason: '参数冲突' }];
    vi.mocked(api).mockResolvedValueOnce({ ...data, definitions: [{ ...temperature, disabledWhen }, effort] });
    await render({ temperature: { mode: 'custom', value: 0 } });
    expect(host.querySelector<HTMLInputElement>('[aria-label="温度数值"]')?.disabled).toBe(false);
    act(() => host.querySelector<HTMLButtonElement>('.parameter-actions button')!.click());
    expect(change).toHaveBeenCalledWith({ parameterSettings: {} });
    expect(api).toHaveBeenCalledTimes(1);
  });

  it('原模型不可用时可返回重选，不掩盖失败或改写草稿', async () => {
    vi.mocked(api).mockRejectedValueOnce(new ApiError('RESOURCE_NOT_FOUND', 404));
    await render();
    expect(host.textContent).toContain('重新选择模型');
    expect(host.textContent).not.toContain('RESOURCE_NOT_FOUND');
    const choose = Array.from(host.querySelectorAll('button')).find(b => b.textContent === '重新选择模型');
    act(() => choose!.click());
    expect(chooseModel).toHaveBeenCalledTimes(1);
    expect(change).not.toHaveBeenCalled();
  });
});
