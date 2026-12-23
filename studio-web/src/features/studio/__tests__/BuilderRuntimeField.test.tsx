import { describe, expect, it } from 'vitest';
import type { Deployment } from '@/shared/api/client';
import { fitsRuntime } from '../builder/BuilderRuntimeField';

const model: Deployment = {
  id: 'model', name: 'Test', providerId: 'p', credentialId: 'c', version: 1, protocol: 'anthropic',
  config: {
    name: 'Test', model: 'test', providerId: 'p', credentialId: 'c',
    capabilities: { operations: ['chat'], vision: false, parameters: [], cancel: false },
    parameters: {}, endpointConfig: {},
  },
};

describe('Agent model protocol compatibility', () => {
  it.each(['pi','google-adk'] as const)('%s 仅在受控会话下可使用标准 Responses 和完整 OpenAI Chat URL', runtime=>{
    const responses={...model,protocol:'openai-responses'};
    expect(fitsRuntime(runtime,responses,undefined,'execution')).toBe(true);
    expect(fitsRuntime(runtime,responses,undefined,'required')).toBe(true);
    expect(fitsRuntime(runtime,responses,undefined,'off')).toBe(false);
    const full:Deployment={...model,config:{...model.config,endpointConfig:{
      chat:{adapter:'openai',addressMode:'full-url',timeoutMs:30000},
    }}};
    expect(fitsRuntime(runtime,full,undefined,'execution')).toBe(true);
    expect(fitsRuntime(runtime,full,undefined,'required')).toBe(true);
    expect(fitsRuntime(runtime,full,undefined,'off')).toBe(false);
    expect(fitsRuntime(runtime,full)).toBe(false);
  });
  it('restricts inherited Anthropic routes to AgentScope when runtime metadata is absent', () => {
    expect(fitsRuntime('agentscope', model)).toBe(true);
    expect(fitsRuntime('pi', model)).toBe(false);
    expect(fitsRuntime('google-adk', model)).toBe(false);
  });

  it('uses the configured chat adapter before the provider default', () => {
    const configured: Deployment = { ...model, protocol: 'openai', config: {
      ...model.config, endpointConfig: {
        chat: { adapter: 'anthropic', addressMode: 'inherit', timeoutMs: 30000 },
      },
    } };
    expect(fitsRuntime('pi', configured)).toBe(false);
    expect(fitsRuntime('google-adk', { ...model, protocol: 'openai' })).toBe(true);
    expect(fitsRuntime('pi', configured, [
      { id: model.id, name: model.name, model: 'test', runtimes: ['pi'] },
    ])).toBe(true);
  });
});
