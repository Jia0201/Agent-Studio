// @vitest-environment jsdom
import { act, useState } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { parameterDefinitionSchema, type ParameterSettings } from '@agent-studio/contracts/legacy';
import { api, type Deployment } from '@/shared/api/client';
import { DebugPanel } from '../DebugPanel';

vi.mock('@/shared/api/client', async importOriginal => ({
  ...await importOriginal<typeof import('@/shared/api/client')>(),
  api: vi.fn(),
}));

const blocked = [{ key: 'thinking_mode', equals: 'enabled', reason: '请先关闭思考模式' }];
const definitions = [
  { key: 'temperature', label: '温度', type: 'number', min: 0, max: 2, step: 0.1,
    providerDefaultValue: 0, platformDefaultMode: 'custom', platformDefaultValue: 1.2, disabledWhen: blocked },
  { key: 'top_p', label: 'Top-p', type: 'number', min: 0, max: 1, step: 0.05, disabledWhen: blocked },
  { key: 'top_k', label: 'Top-k', type: 'integer', min: 0, advanced: true },
  { key: 'max_tokens', label: '最大输出 Token', type: 'integer', min: 1, advanced: true, providerDefaultValue: 4096 },
  { key: 'thinking_mode', label: '思考模式', type: 'enum', options: ['enabled', 'disabled'], advanced: true },
  { key: 'reasoning_effort', label: '思考强度', type: 'enum', options: ['low', 'high'], support: 'unverified' },
  { key: 'tools', label: '工具调用', type: 'json' },
].map(item => parameterDefinitionSchema.parse({ definitionVersion: 1, support: 'supported', ...item }));

let host: HTMLDivElement, root: Root;
const parameters = vi.fn(), settings = vi.fn(), systemTemplate = vi.fn();
function Harness() {
  const [value, setValue] = useState<ParameterSettings>({});
  return <DebugPanel open side="A" tab="参数" operation="chat" deployment={{ id: 'model' } as Deployment}
    candidates={[]} onClose={vi.fn()} onSide={vi.fn()} onTab={vi.fn()} onRun={vi.fn()} onAttempt={vi.fn()}
    notify={vi.fn()} parameterSettings={value} onParameters={parameters} onSystemTemplate={systemTemplate}
    onParameterSettings={next => { settings(next); setValue(next); }} />;
}
async function mount(thinkingDefault?: string, conditional = false) {
  vi.mocked(api).mockResolvedValue({
    definitions: definitions.map(item => {
      if (item.key === 'thinking_mode') return { ...item, providerDefaultValue: thinkingDefault };
      if (conditional && item.key === 'temperature') return { ...item, disabledWhen: undefined, providerDefaultsByThinkingMode: { enabled: 0.6, disabled: 0 } };
      if (conditional && item.key === 'top_p') return { ...item, disabledWhen: undefined, providerDefaultsByThinkingMode: { enabled: 0.95 } };
      return item;
    }),
    personalDefaults: { temperature: { mode: 'custom', value: 1.6 } },
    resolvedParameters: { temperature: 1.6 },
  });
  await act(async () => root.render(<Harness />));
}
const input = (label: string) => host.querySelector<HTMLInputElement>(`input[aria-label="${label}"]`)!;
async function fill(label: string, text: string) {
  await act(async () => {
    const field = input(label);
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(field, text);
    field.dispatchEvent(new Event('input', { bubbles: true }));
  });
}
async function chooseThinking(option: string) {
  await act(async () => host.querySelector<HTMLButtonElement>('button[aria-label="思考模式"]')!.click());
  const options = document.querySelectorAll<HTMLButtonElement>('[role="option"]');
  await act(async () => [...options].find(item => item.textContent === option)!.click());
}
beforeEach(() => {
  vi.clearAllMocks();
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
});
afterEach(() => {
  act(() => root.unmount());
  host.remove();
  vi.unstubAllGlobals();
});

describe('模型广场临时调参', () => {
  it('系统提示词框仍可选择提示词模板', async () => {
    vi.mocked(api).mockResolvedValue({
      definitions: [parameterDefinitionSchema.parse({
        key: 'system', label: '系统提示词', type: 'string', support: 'supported', definitionVersion: 1,
      })],
    });
    await act(async () => root.render(<Harness />));
    const field = host.querySelector('textarea[aria-label="系统提示词"]')!.closest('.trial-parameter')!;
    const select = [...field.querySelectorAll('button')].find(button => button.textContent === '选择提示词')!;
    await act(async () => select.click());
    expect(systemTemplate).toHaveBeenCalledTimes(1);
  });

  it('只读厂商默认，显示已公布的零和未知值，不自动提交个人或平台值', async () => {
    await mount();
    expect(vi.mocked(api).mock.calls[0][0]).toBe('/deployments/model/parameter-settings?operation=chat&parameterBase=provider-default');
    expect(input('温度数值').value).toBe('');
    expect(input('温度数值').placeholder).toBe('0');
    expect(input('Top-p数值').placeholder).toBe('厂商默认');
    expect(input('最大输出 Token').placeholder).toBe('4096');
    for (const label of ['温度数值', 'Top-p数值', 'Top-k', '最大输出 Token']) {
      expect(input(label).closest('details')).toBeNull();
      expect(input(label).disabled).toBe(false);
    }
    expect(host.querySelector('[aria-label="思考模式"]')?.textContent).toBe('厂商默认');
    expect(host.textContent).not.toMatch(/保存|未开放|工具调用|思考强度/);
    expect(settings).not.toHaveBeenCalled();
    expect(parameters).not.toHaveBeenCalled();
  });

  it('直接调整、清空、恢复默认只发送用户保留的自定义项', async () => {
    await mount();
    await fill('温度数值', '0');
    await fill('Top-k', '8');
    expect(parameters).toHaveBeenLastCalledWith({ temperature: 0, top_k: 8 });
    await fill('Top-k', '');
    expect(settings).toHaveBeenLastCalledWith({ temperature: { mode: 'custom', value: 0 } });
    expect(parameters).toHaveBeenLastCalledWith({ temperature: 0 });
    await act(async () => [...host.querySelectorAll('button')].find(item => item.textContent === '恢复默认')!.click());
    expect(settings).toHaveBeenLastCalledWith({});
    expect(parameters).toHaveBeenLastCalledWith({});
    expect(input('温度数值').value).toBe('');
    expect(api).toHaveBeenCalledTimes(1);
  });

  it('滑块按厂商公布的温度起步，键盘调整生成临时值，清空后再次省略', async () => {
    await mount();
    const thumb = host.querySelector<HTMLElement>('[role="slider"][aria-label="温度"]')!;
    expect(thumb.getAttribute('aria-valuenow')).toBe('0');
    expect(host.querySelector('[role="slider"][aria-label="Top-p"]')).toBeNull();
    await act(async () => {
      thumb.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowRight', bubbles: true }));
    });
    expect(parameters).toHaveBeenLastCalledWith({ temperature: 0.1 });
    expect(input('温度数值').value).toBe('0.1');
    await fill('温度数值', '');
    expect(parameters).toHaveBeenLastCalledWith({});
    expect(thumb.getAttribute('aria-valuenow')).toBe('0');
  });

  it('没有开放的参数时只保留空态', async () => {
    vi.mocked(api).mockResolvedValue({
      definitions: definitions.map(item => item.key === 'tools' ? item : { ...item, disabledReason: '当前模型不支持' }),
    });
    await act(async () => root.render(<Harness />));
    expect(host.textContent).toContain('当前操作暂无可调参数');
    expect(host.textContent).not.toMatch(/工具调用|未开放|恢复默认|保存|温度/);
    expect(settings).not.toHaveBeenCalled();
  });

  it('按厂商默认思考模式禁用冲突项，切换或恢复思考模式时移除冲突值', async () => {
    await mount('enabled');
    expect(input('温度数值').disabled).toBe(true);
    expect(input('Top-p数值').disabled).toBe(true);
    await chooseThinking('关闭');
    expect(input('温度数值').disabled).toBe(false);
    await fill('温度数值', '0.7');
    await fill('Top-p数值', '0.8');
    await fill('最大输出 Token', '512');
    await chooseThinking('开启');
    expect(parameters).toHaveBeenLastCalledWith({ thinking_mode: 'enabled', max_tokens: 512 });
    expect(input('温度数值').value).toBe('');
    await chooseThinking('关闭');
    await fill('温度数值', '0.4');
    await chooseThinking('厂商默认（开启）');
    expect(parameters).toHaveBeenLastCalledWith({ max_tokens: 512 });
    expect(settings).toHaveBeenLastCalledWith({ max_tokens: { mode: 'custom', value: 512 } });
    expect(input('温度数值').disabled).toBe(true);
  });

  it('随思考模式切换默认值，只更新占位，保留不冲突的手动值', async () => {
    await mount('enabled', true);
    expect(input('温度数值').placeholder).toBe('0.6');
    expect(input('Top-p数值').placeholder).toBe('0.95');
    await chooseThinking('关闭');
    expect(input('温度数值').placeholder).toBe('0');
    expect(input('Top-p数值').placeholder).toBe('厂商默认');
    expect(parameters).toHaveBeenLastCalledWith({ thinking_mode: 'disabled' });
    await fill('温度数值', '0.3');
    await chooseThinking('厂商默认（开启）');
    expect(input('温度数值').value).toBe('0.3');
    expect(parameters).toHaveBeenLastCalledWith({ temperature: 0.3 });
  });
});
