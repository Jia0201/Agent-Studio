import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { History, MessagesSquare } from 'lucide-react';
import { api, ApiError, errorText, formatDate, put, type Actor } from '@/shared/api/client';
import type { AgentRuntimeId } from '@/shared/api/runtimeApi';
import { ErrorMessage, RefreshButton, StudioQueryError } from '@/shared/ui';
import './hooks-settings.css';

const endpoint = '/settings/hooks/context-compaction';
const runtimes = { agentscope: 'AgentScope', pi: 'Pi', 'google-adk': 'Google ADK' } satisfies Record<AgentRuntimeId, string>;
const statuses = { running: '进行中', succeeded: '成功', failed: '失败', cancelled: '已取消' };

type Trigger = {
  id: string;
  sessionId: string;
  runId: string;
  runtime: AgentRuntimeId;
  status: keyof typeof statuses;
  triggeredAt: string;
  finishedAt: string | null;
};
type Update = { enabled: boolean; revision: number };
type Settings = Update & { records: Trigger[] };

function timestamp(value: unknown) {
  return typeof value === 'string' && /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z$/.test(value)
    && Number.isFinite(Date.parse(value));
}

function validTrigger(record: Trigger) {
  return record && Object.keys(record).length === 7 &&
    [record.id, record.sessionId, record.runId].every(id => typeof id === 'string' && /^[a-zA-Z0-9_-]{1,128}$/.test(id)) &&
    typeof record.runtime === 'string' && Object.hasOwn(runtimes, record.runtime) &&
    typeof record.status === 'string' && Object.hasOwn(statuses, record.status) &&
    timestamp(record.triggeredAt) && (record.status === 'running' ? record.finishedAt === null : timestamp(record.finishedAt));
}

function checked(data: Settings) {
  if (!data || Object.keys(data).length !== 3 || typeof data.enabled !== 'boolean' ||
      !Number.isSafeInteger(data.revision) || data.revision < 0 ||
      !Array.isArray(data.records) || data.records.length > 50 || !data.records.every(validTrigger)) {
    throw new Error('无法确认对话压缩设置和触发记录，请重新加载。');
  }
  return data;
}

function forbidden(error: unknown) {
  return error instanceof ApiError && error.code === 'PLATFORM_ADMIN_REQUIRED';
}

function hookError(error: unknown, writing: boolean) {
  if (error instanceof ApiError) {
    if (error.status === 403) return '当前请求未获授权，请刷新后重试。';
    switch (error.code) {
      case 'HOOK_REVISION_CONFLICT': return '设置已被其他管理员修改，请重新加载后确认最新状态。';
      case 'HOOK_CONFIG_INVALID': return '对话压缩配置无效，请重新加载后再试。';
      case 'HOOK_STORAGE_UNAVAILABLE': return '暂时无法访问钩子配置和触发记录，请稍后重新加载。';
      case 'HOOK_RUNTIME_UNAVAILABLE': return '对话压缩运行服务暂时不可用，请稍后重新加载。';
    }
  }
  return writing ? '尚未确认修改结果，请重新加载并核对开关状态。' : errorText(error);
}

function TriggerHistory({ records }: { records: Trigger[] }) {
  return <section className="hooks-history" aria-label="触发记录">
    <header><h3>触发记录</h3><span>最近 50 条</span></header>
    {!records.length ? <div className="hooks-empty" role="status"><History aria-hidden="true"/>暂无触发记录</div> :
      <div className="studio-table-scroll">
        <table className="studio-table" aria-label="对话压缩触发记录">
          <thead><tr>{['触发时间', '执行底座', '会话 ID', '运行 ID', '状态'].map(label =>
            <th key={label} scope="col">{label}</th>)}</tr></thead>
          <tbody>{records.map(record => <tr key={record.id}>
            <td data-label="触发时间"><time dateTime={record.triggeredAt} title={record.triggeredAt}>{formatDate(record.triggeredAt)}</time></td>
            <td data-label="执行底座">{runtimes[record.runtime]}</td>
            <td data-label="会话 ID"><code>{record.sessionId}</code></td>
            <td data-label="运行 ID"><code>{record.runId}</code></td>
            <td data-label="状态"><span className={'studio-status studio-status--' + record.status}
              title={record.finishedAt ? '结束时间 ' + formatDate(record.finishedAt) : undefined}>
              {statuses[record.status]}
            </span></td>
          </tr>)}</tbody>
        </table>
      </div>}
  </section>;
}

export function HooksSettings({ workspaceId }: { workspaceId?: string }) {
  const client = useQueryClient();
  const actor = client.getQueryData<Actor>(['actor']);
  const key = ['settings', 'context-compaction', actor?.userId, workspaceId ?? actor?.workspaceId];
  const update = useMutation({
    mutationKey: key, retry: false, gcTime: 0,
    mutationFn: async (body: Update) => {
      const result = checked(await put<Settings>(endpoint, body));
      if (result.enabled !== body.enabled || result.revision !== body.revision + 1)
        throw new Error('无法确认对话压缩的修改结果。');
      return result;
    },
  });
  const query = useQuery({
    queryKey: key, retry: false, gcTime: 0, staleTime: 0,
    refetchOnWindowFocus: !update.isPending, refetchOnReconnect: !update.isPending,
    queryFn: async ({ signal }) => checked(await api<Settings>(endpoint, { signal })),
  });
  const busy = query.isFetching || update.isPending;
  const denied = forbidden(query.error) || forbidden(update.error);
  const refresh = async () => {
    await query.refetch();
    update.reset();
  };
  const error = update.error ?? query.error;
  const data = query.data;
  function toggle() {
    if (!data || busy || error || client.isMutating({ mutationKey: key })) return;
    // Only adopt the confirmed workspace response while this settings panel is mounted.
    update.mutate({ enabled: !data.enabled, revision: data.revision }, {
      onSuccess: result => client.setQueryData(key, result),
    });
  }
  return <section className="hooks-settings" aria-label="Hooks 钩子">
    <header>
      <h2>Hooks 钩子</h2>
      {!error && <RefreshButton onRefresh={refresh} busy={busy}/>}
    </header>
    {denied ? <ErrorMessage message="只有平台管理员可以查看和修改当前工作空间的钩子。"/> :
      error ? <StudioQueryError error={hookError(error, update.isError)} retry={refresh} busy={busy}/> :
      !data || !query.isFetchedAfterMount ? <p role="status">正在读取钩子设置…</p> :
      <>
        <div className="hooks-rule">
          <span className="hooks-icon"><MessagesSquare aria-hidden="true"/></span>
          <div className="hooks-copy"><h3>对话压缩</h3><p>各底座按自身规则压缩上下文。修改后，当前工作空间从下一轮对话起使用新设置。</p></div>
          <div className="hooks-control">
            <span role="status">{update.isPending ? '保存中…' : data.enabled ? '已开启' : '已关闭'}</span>
            <button type="button" role="switch" aria-label="对话压缩" aria-checked={data.enabled}
              aria-describedby="hooks-scope" disabled={busy} onClick={toggle}/>
          </div>
          <p id="hooks-scope">仅适用于「仅执行时隔离」模式下由网关持久化的会话，不含托管会话。</p>
        </div>
        <TriggerHistory records={data.records}/>
      </>}
  </section>;
}
