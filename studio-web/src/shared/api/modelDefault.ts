import { queryOptions } from '@tanstack/react-query';
import { api, put, type Actor } from './client';

export type ModelDefault = {
  deploymentId: string | null;
  models: { id: string; name: string; model: string }[];
};

export function chatModelLabel(name: string, model: string) {
  return !model || name.trim() === model.trim() ? name : `${name} · ${model}`;
}

const supportedProtocols = '支持 OpenAI Chat Completions 和 OpenAI Responses。';
export const chatModelErrors: Record<string, string> = {
  AGENT_MODEL_PROTOCOL_UNSUPPORTED: '当前模型的聊天协议不兼容。请在「模型管理」中检查接口协议，或切换模型。' + supportedProtocols,
  AGENT_MODEL_ADAPTER_UNSUPPORTED: '当前模型的聊天适配器不兼容。请在「模型管理」中检查协议适配器，或切换模型。' + supportedProtocols,
  AGENT_FULL_URL_ENDPOINT_UNSUPPORTED: '聊天接口地址无效。请在「模型管理」中检查地址模式，使用完整网址时需包含接口路径。',
  AGENT_CHAT_MODEL_REQUIRED: '所选模型不支持聊天。请在「模型管理」中检查模型能力，或切换到聊天模型。',
};

export function modelDefaultQuery(actor: Pick<Actor, 'userId' | 'workspaceId'> | undefined) {
  return queryOptions({
    queryKey: ['model-default', actor?.userId, actor?.workspaceId],
    queryFn: ({ signal }) => api<ModelDefault>('/model-default', { signal }),
    enabled: !!actor,
    staleTime: 0,
    retry: false,
  });
}

export function setModelDefault(deploymentId: string | null) {
  return put<ModelDefault>('/model-default', { deploymentId });
}

export function selectedModel(data?: ModelDefault) {
  return data?.models.find((model) => model.id === data.deploymentId);
}
