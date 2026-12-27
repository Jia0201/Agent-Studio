import { useQuery, useQueryClient } from '@tanstack/react-query';
import { ApiError, type Actor } from '@/shared/api/client';
import { fetchAgentRuntimes, type AgentRuntimeDescriptor } from '@/shared/api/runtimeApi';
import { readCompaction, readSandbox } from './runtimePolicies';

export const names = {agentscope: 'AgentScope', pi: 'Pi Agent', 'google-adk': 'Google ADK'};
export const features = [
  ['skills', 'Skills'], ['mcp', 'MCP 工具'], ['streaming', '流式回复'], ['cancel', '停止生成'],
  ['durable-history', '保存会话历史'], ['session-tree', '会话分支'], ['native-compaction', '原生对话压缩'],
  ['fixed-team', '固定团队'], ['tool-hooks', '工具钩子'], ['react', 'ReAct'], ['agent-loop', 'Agent 循环'],
  ['jsonl', 'JSONL 记录'], ['llm-agent', 'LLM Agent'], ['runner', 'Runner'], ['base-llm', 'Base LLM'],
];

export type RuntimeRow = Pick<AgentRuntimeDescriptor, 'id' | 'version' | 'enabled' | 'available' | 'capabilities'>;
const supported = new Set(features.map(([id]) => id));

async function readCatalog(signal: AbortSignal) {
  const {connected, payload, httpStatus} = await fetchAgentRuntimes(signal);
  if (!connected) throw new ApiError('无法读取执行底座。', httpStatus ?? 0);
  const entries = payload.runtimes;
  if (!entries.every(item => item && typeof item.id === 'string' && Object.hasOwn(names, item.id)
      && typeof item.version === 'string' && /^[a-zA-Z0-9_.+-]{1,40}$/.test(item.version)
      && typeof item.available === 'boolean' && typeof item.enabled === 'boolean' && (item.enabled || !item.available)
      && Array.isArray(item.capabilities) && item.capabilities.every(capability => typeof capability === 'string'))
      || new Set(entries.map(row => row.id)).size !== entries.length) {
    throw new Error('底座信息不完整。');
  }
  const rows: RuntimeRow[] = entries.map(({id, version, enabled, available, capabilities}) => ({
    id, version, enabled, available, capabilities: capabilities.filter(item => supported.has(item)),
  }));
  const mode = payload.sessionIsolation;
  return {rows, mode: mode === 'execution' || mode === 'required' || mode === 'off' ? mode : undefined};
}

const fresh = {retry: false, gcTime: 0, staleTime: 0} as const;

export function useRuntimeOverview(platformAdmin: boolean, workspaceId?: string) {
  const actor = useQueryClient().getQueryData<Actor>(['actor']);
  const scope = ['settings', 'runtime', actor?.userId, workspaceId ?? actor?.workspaceId];
  const catalog = useQuery({...fresh, queryKey: scope, queryFn: ({signal}) => readCatalog(signal)});
  // Keep the audit history out of the overview cache. Permission is checked by both platform endpoints.
  const compaction = useQuery({...fresh, queryKey: [...scope, 'compaction'], enabled: platformAdmin,
    queryFn: async ({signal}) => (await readCompaction(signal)).enabled});
  const sandbox = useQuery({...fresh, queryKey: [...scope, 'sandbox'], enabled: platformAdmin,
    queryFn: ({signal}) => readSandbox(signal)});
  const queries = platformAdmin ? [catalog, compaction, sandbox] : [catalog];
  const busy = queries.some(query => query.isFetching);
  const refresh = () => Promise.all(queries.map(query => query.refetch()));
  const data = catalog.isSuccess ? catalog.data : undefined;
  return {catalog, compaction, sandbox, busy, refresh, data};
}
