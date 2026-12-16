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
