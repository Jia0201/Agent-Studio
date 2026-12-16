import type { Deployment } from '@/shared/api/client';
import type { AgentRuntimeId } from '@/shared/api/runtimeApi';
import { Select } from '@/shared/ui';
import type { Draft, ModelOptions } from './session';

export const runtimeNames = { agentscope:'AgentScope', pi:'Pi', 'google-adk':'Google ADK' } as const;

export function fitsRuntime(runtime: Draft['runtime'], model?: Deployment, directory?: ModelOptions['models']) {
  if (!runtime || runtime === 'agentscope' || !model) return true;
  const supported = directory?.find(m => m.id === model.id)?.runtimes;
  if (supported) return supported.includes(runtime);
  // Older directories only supplied model names. Check the explicit route when available.
  const endpoint = model.config.endpointConfig?.chat;
  const protocol = endpoint?.adapter ?? model.protocol;
  return protocol !== 'openai-responses' && protocol !== 'anthropic' && endpoint?.addressMode !== 'full-url';
}

export function runtimeConstraint(draft: Draft) {
  if (!draft.runtime || draft.runtime === 'agentscope') return '';
  const v = draft.execution;
  if (v && (v.members.length || v.collaboration !== 'single')) return '多智能体协作';
  if (draft.memoryResourceIds.length) return '记忆';
  if (v && (v.mode === 'plan' || typeof v.maxTokens === 'number' || typeof v.timeoutSeconds === 'number'))
    return '当前执行设置';
  return '';
}

export function BuilderRuntimeField({draft, disabled, onChange}: {
  draft: Draft; disabled: boolean; onChange: (runtime:AgentRuntimeId) => void;
}) {
  return <div>
    <span>执行底座</span>
    <Select aria-label="应用执行底座" value={draft.runtime ?? 'agentscope'} disabled={disabled}
      onValueChange={id => onChange(id as AgentRuntimeId)}>
      {Object.entries(runtimeNames).map(([id, name]) => <option key={id} value={id}>{name}</option>)}
    </Select>
  </div>;
}
