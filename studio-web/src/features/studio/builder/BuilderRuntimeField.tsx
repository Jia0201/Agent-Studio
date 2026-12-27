import type { AgentRuntimeId } from '@/shared/api/runtimeApi';
import { Select } from '@/shared/ui';
import type { Draft } from './session';
export { fitsRuntime } from '@/features/agents/creation/modelChoices';

export const runtimeNames = { agentscope:'AgentScope', pi:'Pi', 'google-adk':'Google ADK' } as const;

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
