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

let root: Root;
let host: HTMLDivElement;
let client: QueryClient;
const change = vi.fn();
const chooseModel = vi.fn();

async function render(settings?: ParameterSettings, deploymentId = member.deploymentId) {
  await act(async () => root.render(
    <QueryClientProvider client={client}>
      <MemberParameters member={{ ...member, deploymentId, parameterSettings: settings }}
        change={change} onChooseModel={chooseModel} onSave={vi.fn()} saving={false} hideSave />
    </QueryClientProvider>,
  ));
  await act(async () => {
    await vi.waitFor(() => expect(client.isFetching()).toBe(0));
    await new Promise(resolve => setTimeout(resolve, 0));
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
    expect(host.querySelector('details')?.textContent).toContain('思考强度');
    expect(host.querySelector('[role="alert"]')).toBeNull();
    expect(host.textContent).not.toContain('未填写的自定义项');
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
