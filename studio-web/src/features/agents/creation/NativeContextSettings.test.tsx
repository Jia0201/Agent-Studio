// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { createAgentApplicationSchema, patchAgentDraftSchema } from '@agent-studio/contracts/legacy/agent/applications';
import { NativeContextSettings } from './NativeContextSettings';
import { clearCompaction, existingContextScope, nativeContextError, runtimeSettingError, type ContextScope } from './nativeContext';
import { executionFromDefinition, initialExecution, withExecution, type ExecutionDraft } from './execution';
import { createRequestBody } from '../components/ApplicationCreate';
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
    const request = createRequestBody({name:'订单助手', goal:'', kind:'single', runtime, execution});
    expect(createAgentApplicationSchema.parse(JSON.parse(request)).execution).toEqual(execution);
    const definition = withExecution({...single, runtime}, execution);
    const restored = patchAgentDraftSchema.parse({definition}).definition;
    expect(executionFromDefinition(restored)).toEqual(execution);
    expect(clearCompaction(executionFromDefinition(restored))).toEqual(initialExecution());
  });

  it('不允许未确认的环境、非 execution 服务或跨底座设置，也不覆盖旧值', () => {
    for (const isolation of ['off','required',undefined] as const)
      expect(nativeContextError(manual, {isolation})).toContain('运行环境');
    expect(nativeContextError(manual, {...engine,runtime:'pi'})).toContain('不匹配');
    const definition = withExecution({...single, members:[{...single.members[0], memoryWrite:'append_reply'}]}, manual);
    expect(nativeContextError(manual, existingContextScope(definition,'execution'))).toContain('原生服务');
    expect(definition.execution?.harnessCompaction?.triggerMessages).toBe(30);
    for (const patch of [{mode:'plan'}, {collaboration:'teams'}, {timeoutSeconds:1}, {maxTokens:0}] as const)
      expect(nativeContextError({...manual,...patch}, engine)).toContain('原生服务');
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

  it('Harness 阈值大于最近保留条数，允许关闭按条数触发，托管模式显式清除冲突', () => {
    mount({runtime:'agentscope'});
    expect(inputs().map(i=>i.value)).toEqual(['50']);
    expect(value.harnessCompaction).toBeUndefined();
    edit(0,'20');
    expect(error()).toContain('21');
    edit(0,'0');
    expect(value.harnessCompaction).toEqual({triggerMessages:0});
    expect(error()).toBeUndefined();
    mount({managed:true}, value);
    expect(inputs()).toHaveLength(0);
    expect(error()).toContain('原生服务');
    act(() => host.querySelector('button')!.click());
    expect(value.harnessCompaction).toBeUndefined();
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
