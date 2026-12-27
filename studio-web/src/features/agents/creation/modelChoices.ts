import type { Deployment } from '@/shared/api/client';
import type { AgentRuntimeId } from '@/shared/api/runtimeApi';
import type { SessionIsolationMode } from '@agent-studio/contracts/legacy/agent/sandbox';

type ChatModel = {id: string; name: string; model: string; runtimes?: AgentRuntimeId[]};
type ModelDirectory = ChatModel[];

// Prefer server capability metadata. The general deployments list only exposes the configured endpoint.
export function fitsRuntime(runtime: AgentRuntimeId | undefined, model?: Deployment, directory?: ModelDirectory, isolation?: SessionIsolationMode) {
  if (!model) return true;
  const supported = directory?.find(m => m.id === model.id)?.runtimes;
  if (supported) return supported.includes(runtime ?? 'agentscope');
  const endpoint = model.config.endpointConfig?.chat;
  const protocol = endpoint?.adapter ?? model.protocol;
  if (!runtime || runtime === 'agentscope') return !protocol || ['openai','openai-responses','anthropic'].includes(protocol);
  if (protocol === 'openai-responses') return isolation === 'execution' || isolation === 'required';
  return (!protocol || protocol === 'openai') &&
    (endpoint?.addressMode !== 'full-url' || isolation === 'execution' || isolation === 'required');
}

export function chatDeployments(models: Deployment[], runtime?: AgentRuntimeId, isolation?: SessionIsolationMode, directory?: ModelDirectory) {
  return models.filter(item => item.available !== false && item.config.capabilities.operations.includes('chat') &&
    (!directory || directory.some(m=>m.id===item.id)) && fitsRuntime(runtime,item,directory,isolation));
}
