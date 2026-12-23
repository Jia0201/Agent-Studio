import { isolationLabels, type AgentRuntimeId } from '@/shared/api/runtimeApi';

export const bindLabels = { loopback: '仅本机', any: '所有网络接口', specific: '指定地址' };
export const runtimeLabels = { agentscope: 'AgentScope', pi: 'Pi', 'google-adk': 'Google ADK' } satisfies Record<AgentRuntimeId, string>;

export type AgentGatewayPolicy = {
  port: number;
  bindScope: keyof typeof bindLabels;
  sessionIsolation: keyof typeof isolationLabels;
  controlAuth: 'bearer';
  dataAuth: 'internalTokenAndNamespace';
  rejectBrowserHeaders: true;
  publicGetPaths: string[];
  enabledRuntimes: AgentRuntimeId[];
  ipAllowlist: false;
  modelEndpointAllowlistCount: number;
  modelEndpointOrigins: string[];
  requestRateLimit: false;
  httpMaxThreads: number;
  httpBacklog: number;
  scopedJsonMaxBytes: number | null;
};

const publicPaths = ['/healthz', '/api/v1/runtimes', '/internal/isolated/api/v1/runtimes'];

// Explicit default ports are meaningful here. Do not normalize or render a full endpoint URL.
function validOrigin(value: unknown) {
  return typeof value === 'string' && value.length <= 300 &&
    /^https?:\/\/(?:[a-z0-9.-]+|\[[a-f0-9:.]+\])(?::[1-9]\d{0,4})?$/.test(value) && URL.canParse(value);
}

export function checkedPolicy(data: AgentGatewayPolicy) {
  const scoped = data?.sessionIsolation !== 'off';
  const origins = data?.modelEndpointOrigins;
  const runtimes = data?.enabledRuntimes;
  if (!data || Object.keys(data).length !== 15 ||
      !Number.isInteger(data.port) || data.port < 1 || data.port > 65535 ||
      typeof data.bindScope !== 'string' || !Object.hasOwn(bindLabels, data.bindScope) ||
      typeof data.sessionIsolation !== 'string' || !Object.hasOwn(isolationLabels, data.sessionIsolation) ||
      data.controlAuth !== 'bearer' || data.dataAuth !== 'internalTokenAndNamespace' || data.rejectBrowserHeaders !== true ||
      !Array.isArray(data.publicGetPaths) || data.publicGetPaths.length !== (scoped ? 3 : 2) ||
      !data.publicGetPaths.every((path, index) => path === publicPaths[index]) ||
      !Array.isArray(runtimes) || !runtimes.length || runtimes.length > 3 || new Set(runtimes).size !== runtimes.length ||
      !runtimes.every(id => typeof id === 'string' && Object.hasOwn(runtimeLabels, id)) ||
      data.ipAllowlist !== false || !Number.isInteger(data.modelEndpointAllowlistCount) ||
      data.modelEndpointAllowlistCount < 0 || data.modelEndpointAllowlistCount > 2147483647 ||
      !Array.isArray(origins) || origins.length > 100 || origins.length > data.modelEndpointAllowlistCount ||
      !origins.every((origin, index) => validOrigin(origin) && (!index || origins[index - 1] < origin)) ||
      data.requestRateLimit !== false || data.httpMaxThreads !== 64 || data.httpBacklog !== 128 ||
      data.scopedJsonMaxBytes !== (scoped ? 8388608 : null)) {
    throw new Error('未能确认 Agent 网关策略。');
  }
  return data;
}
