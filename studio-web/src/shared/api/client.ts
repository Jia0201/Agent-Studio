import type { Capabilities, DeploymentInput, Json, Operation, ParameterDefinition, ParameterKey, ParameterSettings, Parameters, Protocol, RunView, Status, Usage } from '@agent-studio/contracts/legacy/index';

export type Actor = { userId: string; workspaceId: string; role: 'admin' | 'member'; workspaceName: string; environment: string; mockEnabled: boolean };
export type Provider = { id: string; name: string; protocol: Protocol; baseUrl: string; origin?:'builtin'|'custom'|'legacy'; catalogProviderId?:string|null; catalogRevision?:string|null; profileId?:string|null; connectionConfig?:Record<string,unknown>|null; enabled?:boolean; revision?:number };
export type Credential = { id: string; providerId: string; alias: string; mask: string; enabled: boolean; revoked: boolean };
export type Deployment = {
  id: string;
  name: string;
  providerId: string;
  credentialId: string;
  version: number;
  publicModelVersionId?: string | null;
  catalogModelId?: string | null;
  catalogProviderId?: string | null;
  protocol?: Protocol;
  baseUrl?: string;
  sourceName?: string;
  apiKeyConfigured?: boolean;
  apiKeyMask?: string;
  available?: boolean;
  config: DeploymentInput;
};
export type Conversation = { id: string; title: string; createdAt: string };
export type Experiment = { id: string; name: string; snapshot: import('@agent-studio/contracts/legacy/index').Submit; createdAt: string };
export type UsageRecord = { id: string; attemptId: string; model: string; operation: Operation; providerId: string; credentialId: string; status: Status; usage: Usage | null; createdAt: string; latencyMs: number | null };
export type UsageSummary = { inputTokens: string | null; outputTokens: string | null; totalTokens: string | null; cacheTokens: string | null; reasoningTokens: string | null; images: string | null; audioSeconds: string | null; videoSeconds: string | null; requests: number; successes: number; unknown: number; missingByField: Record<string, number> };
export type UsageReport = { summary: UsageSummary; series: (UsageSummary & { day: string })[]; records: UsageRecord[]; limit: number };
export type ParameterSettingsView={deploymentId:string;operation:Operation;definitions:ParameterDefinition[];personalDefaults:ParameterSettings;resolvedParameters:Parameters;omittedParameters:ParameterKey[];parameterDefinitionVersion:number};

export class ApiError extends Error { constructor(message: string, public status: number, public code?: string, public details?:Record<string,unknown>) { super(message); } }
export async function apiResponse(path: string, init?: RequestInit): Promise<Response> {
  const headers = new Headers(init?.headers);
  if (init?.method && !['GET', 'HEAD'].includes(init.method)) {
    headers.set('X-Studio-Request', '1');
    if (init.body != null && !(init.body instanceof FormData) &&
        !(init.body instanceof Blob && headers.has('Content-Type'))) {
      headers.set('Content-Type', 'application/json');
    }
  }
  const timeout=AbortSignal.timeout(!init?.method||['GET','HEAD'].includes(init.method)?20000:120000);
  const response = await fetch(`/api${path}`, { ...init, headers, credentials: 'same-origin',signal:init?.signal?AbortSignal.any([init.signal,timeout]):timeout });
  if (!response.ok) { const error = await response.json().catch(() => ({ message: '服务暂时不可用，请稍后重试' })) as Record<string,unknown>; if (response.status === 401 && path !== '/auth/login/password' && path !== '/auth/me' && path !== '/studio/resource-entry') window.dispatchEvent(new Event('studio:session-expired')); const code=typeof error.code==='string'?error.code:typeof error.error==='string'?error.error:undefined;throw new ApiError(typeof error.message==='string'?error.message:code??'请求未完成',response.status,code,error); }
  return response;
}
export async function api<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await apiResponse(path, init);
  return response.json() as Promise<T>;
}
export const post = <T>(path: string, body: unknown = {}) => api<T>(path, { method: 'POST', body: JSON.stringify(body) });
export const put = <T>(path: string, body: unknown) => api<T>(path, { method: 'PUT', body: JSON.stringify(body) });
export const patch = <T>(path: string, body: unknown) => api<T>(path, { method: 'PATCH', body: JSON.stringify(body) });
export const del = <T>(path: string) => api<T>(path, { method: 'DELETE' });
export const errorText = (error: unknown) => error instanceof Error&&error.name==='TimeoutError'?'请求超时，请重试；如刚提交操作，请先确认结果，避免重复提交':error instanceof TypeError && /fetch|network|load/i.test(error.message) ? '网络连接失败，请检查服务连接后重试' : error instanceof Error ? error.message : '操作未完成，请重试';
export const pretty = (value: unknown) => JSON.stringify(value ?? null, null, 2);
export const formatUsage = (value: string | null | undefined) => value == null ? '未提供' : value;
export const formatDate = (date: string) => new Date(date).toLocaleString('zh-CN', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' });
export const downloadJson = (name: string, value: Json | RunView | unknown) => { const url = URL.createObjectURL(new Blob([pretty(value)], { type: 'application/json;charset=utf-8' })); const anchor = document.createElement('a'); anchor.href = url; anchor.download = name; anchor.click(); setTimeout(() => URL.revokeObjectURL(url), 1000); };
export const supportedOperations: Record<Protocol, Operation[]> = { mock: ['chat','image','image-edit','tts','asr','video','embedding','rerank','decision'], openai: ['chat','image','image-edit','tts','asr','video','embedding'], anthropic: ['chat'], gemini: ['chat'], cohere: ['rerank'], jev: ['decision'] };
export const parameterNames: Record<keyof import('@agent-studio/contracts/legacy/index').Parameters, string> = { system: '系统提示词', temperature: '温度', max_tokens: '最大输出 Token', top_p: 'Top-p（核采样）', top_k:'Top-k', thinking_mode:'思考模式', reasoning_effort:'思考强度', size: '输出尺寸', n: '图片张数', quality: '图像质量', voice: '音色', speed: '语速', response_format: '音频格式', language: '识别语言', seconds: '视频时长（秒）', dimensions: '向量维度', top_n: '返回条数', tools: '函数定义（仅保留调用结果）' };
export const parameterKeys = Object.keys(parameterNames) as Capabilities['parameters'];
