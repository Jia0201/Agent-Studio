// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { agentDraftDefinitionSchema, createAgentFromDraftSchema, patchAgentDraftSchema } from '@agent-studio/contracts/legacy/agent/applications';
import { NativeContextSettings } from './NativeContextSettings';
import { clearCompaction, existingContextScope, modelWindows, nativeContextError, runtimeSettingError, type ContextScope } from './nativeContext';
import { executionFromDefinition, initialExecution, withExecution, type ExecutionDraft } from './execution';
import { createRequestBody } from '../components/ApplicationCreate';
import { editorDefinition } from './draftSettings';
import type { AgentDraftDefinition } from '../types';

const single: AgentDraftDefinition = {
  kind:'single', templateKey:'single',
  members:[{key:'main', name:'订单助手', role:'客服', systemPrompt:'', deploymentId:null, skillVersionIds:[], mcpConnectionIds:[]}],
};
const manual = {...initialExecution(), harnessCompaction:{triggerMessages:30}};
const engine = {isolation:'execution'} as const;

describe('底座上下文参数', () => {
  it.each([
    ['agentscope', {harnessCompaction:{triggerMessages:0}}],
    ['google-adk', {adkCompaction:{compactionInterval:8, overlapSize:0}}],
    ['pi', {piCompaction:{reserveTokens:0, keepRecentTokens:65535}}],
  ] as const)('创建和编排 PATCH 均保留 %s 原生参数和显式 0', (runtime, params) => {
    const execution = {...initialExecution(), ...params};
    expect(runtimeSettingError(execution, {...engine, runtime})).toBe('');
    const definition = withExecution({...single, runtime}, execution);
    const request = createRequestBody({name:'订单助手', goal:'', definition});
    expect(createAgentFromDraftSchema.parse(JSON.parse(request)).definition).toEqual(editorDefinition(definition));
    const patch = patchAgentDraftSchema.parse({definition});
    const restored = agentDraftDefinitionSchema.parse(patch.definition);
    expect(executionFromDefinition(restored)).toEqual(execution);
    expect(clearCompaction(executionFromDefinition(restored))).toEqual(initialExecution());
  });

  it('不允许未确认的环境、非 execution 服务或跨底座设置，也不覆盖旧值', () => {
    for (const isolation of ['off','required',undefined] as const)
      expect(nativeContextError(manual, {isolation})).toContain('运行环境');
    expect(nativeContextError(manual, {...engine,runtime:'pi'})).toContain('不匹配');
    const definition = withExecution({...single, members:[{...single.members[0], memoryWrite:'append_reply'}]}, manual);
    expect(nativeContextError(manual, existingContextScope(definition,'execution'))).toContain('外部记忆');
    expect(definition.execution?.harnessCompaction?.triggerMessages).toBe(30);
    for (const patch of [{mode:'plan'}, {collaboration:'teams'}, {timeoutSeconds:1}, {maxTokens:0}] as const)
      expect(nativeContextError({...manual,...patch}, engine)).toBe('');
  });
});

describe('上下文编辑', () => {
  let host: HTMLDivElement;
  let root: Root;
  let value: ExecutionDraft;
  beforeEach(() => {
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
    host = document.createElement('div');
    document.body.append(host);
    root = createRoot(host);
  });
  afterEach(() => {
    act(() => root.unmount());
    host.remove();
    vi.unstubAllGlobals();
  });
  function mount(scope: ContextScope, initial = initialExecution()) {
    function render(next: ExecutionDraft) {
      value = next;
      root.render(<NativeContextSettings {...engine} {...scope} value={next} onChange={render}/>);
    }
    act(() => render(initial));
  }
  const inputs = () => [...host.querySelectorAll('input')];
  function edit(index: number, text: string) {
    const input = inputs()[index];
    act(() => {
      Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value')!.set!.call(input, text);
      input.dispatchEvent(new Event('input',{bubbles:true}));
    });
  }
  const error = () => host.querySelector('[role=alert]')?.textContent;

  it('模型版本窗口决定原生触发提示，团队共享参数受最小成员窗口限制', () => {
    const models = [{id:'main', contextWindow:131072}, {id:'child', config:{contextWindow:8192}}];
    const scope = modelWindows([null, 'child'], models, 'main');
    const hint = () => host.querySelector('.sr-only')?.textContent;
    mount({runtime:'agentscope', ...scope});
    expect(hint()).toContain('111,072 Token');
    mount({runtime:'pi', ...scope});
    expect(hint()).toContain('6,144 Token');
    expect(hint()).toContain('最小窗口');
    expect(inputs().map(i => i.value)).toEqual(['2048', '2500']);
    edit(0, '5692');
    expect(error()).toContain('8192');
    mount({runtime:'pi', ...modelWindows(['main'], models)});
    edit(0, '70000');
    expect(error()).toBeUndefined();
    expect(hint()).toContain('61,072 Token');
  });

  it('问号按底座和当前参数说明触发规则，错误仍然直接显示', () => {
    const hint = () => host.querySelector('.sr-only')?.textContent;
    mount({runtime:'agentscope'});
    expect(host.querySelector('[aria-label="压缩规则说明"]')).not.toBeNull();
    expect(host.querySelector('.exe-context-title')?.textContent).toBe('上下文压缩');
    expect(hint()).toContain('50 条消息');
    expect(hint()).toContain('160,000 Token');
    edit(0,'0');
    expect(hint()).toContain('仍会触发');
    mount({runtime:'google-adk'});
    expect(hint()).toContain('8 轮');
    edit(1,'2');
    expect(hint()).toContain('末尾的 2 轮');
    mount({runtime:'pi'});
    expect(hint()).toContain('49,152 Token');
    expect(hint()).toContain('未配置窗口');
    edit(0,'0');
    expect(hint()).toContain('超过 65,536 Token');
    edit(0,'65535');
    expect(error()).toContain('65536');
  });

  it('Harness 阈值大于最近保留条数，允许关闭按条数触发，外部记忆显式清除冲突', () => {
    mount({runtime:'agentscope'});
    expect(inputs().map(i=>i.value)).toEqual(['50']);
    expect(value.harnessCompaction).toBeUndefined();
    edit(0,'20');
    expect(error()).toContain('21');
    edit(0,'0');
    expect(value.harnessCompaction).toEqual({triggerMessages:0});
    expect(error()).toBeUndefined();
    mount({memory:true}, value);
    expect(inputs()).toHaveLength(0);
    expect(error()).toContain('外部记忆');
    act(() => host.querySelector('button')!.click());
    expect(value.harnessCompaction).toBeUndefined();
    expect(error()).toContain('外部记忆');
    mount({memory:false}, value);
    expect(error()).toBeUndefined();
  });

  it('ADK 仅编辑间隔与重叠轮次，空值不能被当成 0', () => {
    mount({runtime:'google-adk'});
    expect(inputs().map(i=>i.value)).toEqual(['8','0']);
    edit(1,'8');
    expect(error()).toContain('小于压缩间隔');
    edit(1,'');
    expect(error()).toBeTruthy();
    edit(1,'7');
    expect(error()).toBeUndefined();
    expect(value.adkCompaction).toEqual({compactionInterval:8, overlapSize:7});
  });

  it('Pi 检查两个预算之和，并保留 0', () => {
    mount({runtime:'pi'});
    expect(inputs().map(i=>i.value)).toEqual(['16384','20000']);
    edit(0,'45536');
    expect(error()).toContain('65536');
    edit(1,'0');
    expect(error()).toBeUndefined();
    expect(value.piCompaction).toEqual({reserveTokens:45536, keepRecentTokens:0});
  });
});
