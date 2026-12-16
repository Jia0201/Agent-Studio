import { api } from './client';
import { controlledSessionMode, type SessionIsolationMode } from '@agent-studio/contracts/legacy/agent/sandbox';

export type AgentRuntimeId = 'agentscope' | 'pi' | 'google-adk';

const agentScopeVersion = '2.0.5';
const agentScopeEngine = `agentscope-service-java-${agentScopeVersion}`;
const PLATFORM_POLLING_ENGINES = new Set([
  agentScopeEngine,
  'agentscope-service-java-2.0.4',
  'pi-agent-java-0.1.0',
  'google-adk-java-1.16.0',
]);

export function isAgentScopeEngine(engine?: string | null): boolean {
  return engine === agentScopeEngine || engine === 'agentscope-service-java-2.0.4';
}

export function usesPlatformPollingEngine(engine?: string | null): boolean {
  return Boolean(engine && PLATFORM_POLLING_ENGINES.has(engine));
}

export interface AgentRuntimeDescriptor {
  id: AgentRuntimeId;
  engineId: string;
  runner?: string;
  displayName: string;
  version: string;
  enabled: boolean;
  available: boolean;
  active: boolean;
  status: 'ready' | 'degraded' | 'disabled' | string;
  upstreamUrl: string;
  license: string;
  capabilities: string[];
  detail: string;
}

export interface AgentRuntimesPayload {
  activeRuntime: AgentRuntimeId;
  startupDefaultRuntime: AgentRuntimeId;
  sessionIsolation?: SessionIsolationMode;
  enabledRuntimes: AgentRuntimeId[];
  runtimes: AgentRuntimeDescriptor[];
  bindings: Record<string, AgentRuntimeId>;
}

export function isolationPolicy(payload?: AgentRuntimesPayload | null): SessionIsolationMode | undefined {
  const mode = payload?.sessionIsolation;
  return mode === 'off' || controlledSessionMode(mode) ? mode : undefined;
}

export const isolationLabels = {
  execution: '仅执行时隔离',
  required: '整会话隔离',
  off: '原生服务',
} satisfies Record<SessionIsolationMode, string>;

export const isolationDescriptions = {
  execution: '普通对话由网关运行，无需 Docker。获授权的脚本只在一次性沙箱中执行。',
  required: '每个对话在独立容器中运行。获授权的脚本另用一次性沙箱。',
  off: '使用原生服务，不启用受控会话或脚本沙箱。',
} satisfies Record<SessionIsolationMode, string>;

export const FALLBACK_RUNTIMES: AgentRuntimesPayload = {
  activeRuntime: 'agentscope',
  startupDefaultRuntime: 'agentscope',
  enabledRuntimes: ['agentscope', 'pi', 'google-adk'],
  bindings: {},
  runtimes: [
    {
      id: 'agentscope',
      engineId: agentScopeEngine,
      displayName: 'AgentScope Java',
      version: agentScopeVersion,
      enabled: true,
      available: true,
      active: true,
      status: 'ready',
      upstreamUrl: 'https://github.com/agentscope-ai/agentscope-java',
      license: 'Apache-2.0',
      capabilities: ['react', 'skills', 'mcp', 'fixed-team', 'streaming', 'cancel'],
      detail: '官方 AgentScope Java 底座',
    },
    {
      id: 'pi',
      engineId: 'pi-agent-java-0.1.0',
      displayName: 'Pi Agent Runtime',
      version: '0.1.0',
      enabled: true,
      available: false,
      active: false,
      status: 'degraded',
      upstreamUrl: 'https://github.com/badlogic/pi-mono',
      license: 'MIT',
      capabilities: ['agent-loop', 'session-tree', 'jsonl', 'tool-hooks', 'skills', 'mcp', 'streaming'],
      detail: '需启动多底座网关（studio-agent-java）后启用',
    },
    {
      id: 'google-adk',
      engineId: 'google-adk-java-1.16.0',
      displayName: 'Google ADK Java',
      version: '1.16.0',
      enabled: true,
      available: false,
      active: false,
      status: 'degraded',
      upstreamUrl: 'https://github.com/google/adk-java',
      license: 'Apache-2.0',
      capabilities: ['llm-agent', 'runner', 'base-llm', 'skills', 'mcp', 'streaming'],
      detail: '需启动多底座网关（studio-agent-java）后启用',
    },
  ],
};

const RUNTIME_BASE = '/agent-runtime/api/v1/runtimes';

async function parseJson<T>(response: Response): Promise<T> {
  const data = (await response.json()) as T & { error?: string };
  if (!response.ok) {
    throw new Error(data.error ?? `底座服务请求失败 (${response.status})`);
  }
  return data;
}

export async function fetchAgentRuntimes(signal?: AbortSignal): Promise<{
  payload: AgentRuntimesPayload;
  connected: boolean;
}> {
  try {
    const response = await fetch(RUNTIME_BASE, {
      method: 'GET',
      headers: { Accept: 'application/json', 'X-Studio-Request': '1' },
      signal,
    });
    if (!response.ok) {
      return { payload: FALLBACK_RUNTIMES, connected: false };
    }
    const payload = (await response.json()) as AgentRuntimesPayload;
    if (!payload || !Array.isArray(payload.runtimes)) {
      return { payload: FALLBACK_RUNTIMES, connected: false };
    }
    return { payload, connected: true };
  } catch {
    return { payload: FALLBACK_RUNTIMES, connected: false };
  }
}

export async function selectActiveAgentRuntime(
  runtimeId: AgentRuntimeId
): Promise<AgentRuntimesPayload> {
  const response = await fetch(`${RUNTIME_BASE}/active`, {
    method: 'PUT',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'application/json',
      'X-Studio-Request': '1',
    },
    body: JSON.stringify({ runtimeId }),
  });
  return parseJson<AgentRuntimesPayload>(response);
}

export async function bindAgentRuntime(
  agentId: string,
  runtimeId: AgentRuntimeId
): Promise<AgentRuntimesPayload> {
  const response = await fetch(
    `${RUNTIME_BASE}/bindings/${encodeURIComponent(agentId)}`,
    {
      method: 'PUT',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'application/json',
        'X-Studio-Request': '1',
      },
      body: JSON.stringify({ runtimeId }),
    }
  );
  return parseJson<AgentRuntimesPayload>(response);
}

export async function closeAgentSandboxSession(
  sessionId: string
): Promise<{ status: string }> {
  const result = await api<{ status: string }>(
    `/agent-sessions/${encodeURIComponent(sessionId)}`,
    { method: 'DELETE' }
  );
  if (result?.status !== 'closed') throw new Error('未收到会话关闭确认，请刷新后核对。');
  return result;
}
