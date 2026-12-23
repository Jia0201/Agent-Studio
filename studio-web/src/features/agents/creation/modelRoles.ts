import type { Deployment } from '@/shared/api/client';
import type { AgentRuntimeId } from '@/shared/api/runtimeApi';
import type { SessionIsolationMode } from '@agent-studio/contracts/legacy/agent/sandbox';
import { chatModelLabel } from '@/shared/api/modelDefault';
import type { ExecutionDraft } from './execution';

export type ModelRoles = NonNullable<ExecutionDraft['modelRoles']>;
export type RoleModel = {id: string; name: string; model: string; runtimes?: AgentRuntimeId[]};
export type RoleDirectory = RoleModel[];

// Prefer server capability metadata. The general deployments list only exposes the configured endpoint.
export function fitsRuntime(runtime: AgentRuntimeId | undefined, model?: Deployment, directory?: RoleDirectory, isolation?: SessionIsolationMode) {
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

export function chatDeployments(models: Deployment[], runtime?: AgentRuntimeId, isolation?: SessionIsolationMode, directory?: RoleDirectory) {
  return models.filter(item => item.available !== false && item.config.capabilities.operations.includes('chat') &&
    (!directory || directory.some(m=>m.id===item.id)) && fitsRuntime(runtime,item,directory,isolation));
}

export function roleChoices(models: Deployment[]): RoleModel[] {
  return models.map(({id, name, config}) => ({id, name, model:config.model}));
}

// Role bindings belong to the application. The platform resolves omissions to defaults at save time.
// Only send editable values, never echo a compiled pin.
export function editableRoles(value: ModelRoles): ModelRoles {
  const {decisionDeploymentId, orchestrationDeploymentId} = value;
  return {
    decisionType:'llm',
    ...(decisionDeploymentId ? {decisionDeploymentId} : {}),
    ...(orchestrationDeploymentId ? {orchestrationDeploymentId} : {}),
  };
}

export function modelRoleError(value: ModelRoles | undefined, models?: RoleDirectory) {
  if (!value) return '';
  const {decisionDeploymentId, orchestrationDeploymentId} = value;
  if (!models) return '';
  if (decisionDeploymentId && !models.some(model => model.id === decisionDeploymentId)) {
    return '原决策模型暂不可用，请重新选择。';
  }
  if (orchestrationDeploymentId && !models.some(model => model.id === orchestrationDeploymentId)) {
    return '原编排模型暂不可用，请重新选择。';
  }
  return '';
}

export function roleSummary(value: ModelRoles | undefined, models: RoleDirectory) {
  function label(id: string | undefined) {
    const model = models.find(m => m.id === id);
    return model ? chatModelLabel(model.name,model.model) : '模型暂不可用';
  }
  const fallback = '使用默认模型';
  return {
    decision: value?.decisionDeploymentId ? label(value.decisionDeploymentId) : fallback,
    orchestration: value?.orchestrationDeploymentId ? label(value.orchestrationDeploymentId) : fallback,
  };
}
