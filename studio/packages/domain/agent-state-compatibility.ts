import type { FrozenAgentSnapshot } from '../contracts/agent/executions';
import { agentApplicationHash } from './agent-applications';

/** Prompt, parameters and presentation can change without replaying tools. */
export function agentStateCompatibility(definition:Pick<FrozenAgentSnapshot,'templateKey'|'members'>){
  return agentApplicationHash({templateKey:definition.templateKey,members:definition.members.map(member=>({
    key:member.key,name:member.name,adapter:member.model.adapter,model:member.model.model,
    tools:member.tools,skills:member.skillVersionIds,mcp:member.mcpConnectionIds,
    allowTargets:member.allowTargets??[],memoryResourceIds:member.memoryResourceIds??[],
  }))});
}
