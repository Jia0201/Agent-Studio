import { useEffect, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Check, ChevronLeft, ChevronRight, Copy, Trash2, X } from 'lucide-react';
import { ApiError, formatDate, type Actor } from '@/shared/api/client';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle } from '@/shared/ui';
import { deleteDebugSession, listDebugSessions, type DebugSession } from '../lib/debugSessions';
import '../styles/debug-session-history.css';

type HistoryProps = {
  applicationId: string;
  deploymentId?: string | null;
  releaseId?: string | null;
  sessionId?: string | null;
  disabled?: boolean;
  onSelect: (sessionId: string, lastRunId: string | null) => void;
  onDeleted: (sessionId: string) => void;
  onClose: () => void;
};

function deleteError(error: unknown) {
  if (error instanceof ApiError) {
    if (error.code === 'SESSION_ACTIVE') return '会话仍在运行，结束后才能删除。';
    if (error.code === 'SESSION_STATE_UNKNOWN') return '会话执行结果未知，请先核对运行状态。';
    if (error.status === 403 || error.status === 404) return '会话已不存在或你没有删除权限。';
  }
  return '删除结果未确认，请重新读取会话列表核实。';
}

function TraceCopy({ session }: { session: DebugSession }) {
  const [feedback, setFeedback] = useState<'copied' | 'manual'>();
  const trace = session.lastRunId && typeof session.traceId === 'string' && /^[a-f0-9]{32}$/.test(session.traceId)
    ? session.traceId : null;
  useEffect(() => {
    if (feedback !== 'copied') return;
    const timer = setTimeout(() => setFeedback(undefined), 1800);
    return () => clearTimeout(timer);
  }, [feedback]);
  async function copy() {
    if (!trace) return;
    try {
      await navigator.clipboard.writeText(trace);
      setFeedback('copied');
    } catch {
      setFeedback('manual');
    }
  }
  return <>
    <button type="button" className="as-icon-button" aria-label="复制 Trace ID" disabled={!trace}
      title={trace ? '复制最近一轮的 Trace ID' : '最近一轮尚未采集到 Trace ID'} onClick={() => void copy()}>
      {feedback === 'copied' ? <Check aria-hidden="true"/> : <Copy aria-hidden="true"/>}
    </button>
    {feedback === 'copied' && <span role="status" className="sr-only">Trace ID 已复制</span>}
    {feedback === 'manual' && trace && <label className="as-history-manual">
      请手动复制 Trace ID
      <input readOnly value={trace} onFocus={e => e.currentTarget.select()}/>
    </label>}
  </>;
}

export function DebugSessionHistory(props: HistoryProps) {
  const actor = useQueryClient().getQueryData<Actor>(['actor']);
  const scope = JSON.stringify([actor?.workspaceId, actor?.userId, actor?.role, props.deploymentId, props.releaseId]);
  return <HistoryPanel key={props.applicationId + scope} scope={scope} {...props}/>;
}

function HistoryPanel({ applicationId, deploymentId, sessionId, disabled, onSelect, onDeleted, onClose, scope }:
  HistoryProps & { scope: string }) {
  const client = useQueryClient();
  const [page, setPage] = useState(1);
  const [target, setTarget] = useState<DebugSession>();
  const scopeKey = ['agent-debug-sessions', applicationId, scope];
  const history = useQuery({
    queryKey: [...scopeKey, page],
    queryFn: ({signal}) => listDebugSessions(applicationId, page, signal, deploymentId),
    retry: false,
  });
  const data = history.data;
  const pages = data && Math.max(1, Math.ceil(data.total / data.pageSize));
  useEffect(() => {
    if (pages && page > pages) setPage(pages);
  }, [page, pages]);

  const deletion = useMutation({
    mutationFn: (id: string) => deleteDebugSession(applicationId, id, deploymentId),
    retry: false,
    networkMode: 'always',
  });
  const blocked = disabled || deletion.isPending;
  const confirm = () => {
    if (blocked || !target) return;
    deletion.mutate(target.sessionId, {
      onSuccess: (_, id) => {
        const previousPage = page > 1 && data?.items.length === 1;
        void client.invalidateQueries({ queryKey: scopeKey, refetchType: previousPage ? 'none' : 'active' });
        if (previousPage) setPage(page - 1);
        onDeleted(id);
      },
      onSettled: () => setTarget(undefined),
    });
  };
  const issue = deletion.isError ? deleteError(deletion.error) : history.isError ? '读取历史会话失败。' : '';
  return <aside className="as-debug-session-history" aria-label="历史会话">
    <header>
      <strong>历史会话</strong>
      <button className="as-icon-button" type="button" aria-label="收起历史会话" title="收起历史会话"
        disabled={deletion.isPending} onClick={onClose}><X aria-hidden="true"/></button>
    </header>
    {issue ? <div className="as-history-note" role="alert">
      {issue}
      <Button size="sm" disabled={history.isFetching} onClick={() => {
        deletion.reset();
        void history.refetch();
      }}>重新读取</Button>
    </div> : !data || page > pages! ? <div className="as-history-note" role="status">正在读取历史会话…</div>
      : !data.items.length ? <div className="as-history-note" role="status">暂无历史会话</div>
      : <>
        <ul key={page}>
          {data.items.map(item => {
            const title = item.title.trim() || '未命名会话';
            const canDelete = item.canDelete === true && !item.deleteBlockedReason;
            const reason = item.deleteBlockedReason === 'SESSION_ACTIVE' ? '会话运行中，暂时无法删除'
              : '会话状态待核实，暂时无法删除';
            return <li key={item.sessionId}>
              <button type="button" className="as-history-select" aria-label={'打开会话 ' + title} title={title}
                aria-current={item.sessionId === sessionId ? 'true' : undefined}
                disabled={blocked} onClick={() => onSelect(item.sessionId, item.lastRunId)}>
                <span>{title}</span>
                <time dateTime={item.updatedAt}>{formatDate(item.updatedAt)}</time>
              </button>
              <TraceCopy key={item.traceId} session={item}/>
              <button className="as-icon-button as-history-delete" type="button" aria-label="删除会话"
                title={canDelete ? '删除会话' : reason} disabled={!canDelete || blocked || history.isFetching}
                onClick={() => setTarget(item)}><Trash2 aria-hidden="true"/></button>
            </li>;
          })}
        </ul>
        <footer>
          <span>共 {data.total} 条</span>
          <button type="button" className="as-icon-button" aria-label="上一页" disabled={page <= 1 || deletion.isPending}
            onClick={() => setPage(page - 1)}><ChevronLeft aria-hidden="true"/></button>
          <span aria-live="polite">{page} / {pages}</span>
          <button type="button" className="as-icon-button" aria-label="下一页" disabled={page >= pages! || deletion.isPending}
            onClick={() => setPage(page + 1)}><ChevronRight aria-hidden="true"/></button>
        </footer>
      </>}
    <Dialog open={!!target} onOpenChange={open => { if (!open && !deletion.isPending) setTarget(undefined); }}>
      <DialogContent>
        <DialogTitle>删除会话？</DialogTitle>
        <DialogDescription className="as-history-delete-description">
          删除后，「{target?.title.trim() || '未命名会话'}」将从历史列表移除，无法继续对话。审计记录仍会保留。
        </DialogDescription>
        <div className="dialog-actions">
          <Button disabled={deletion.isPending} onClick={() => setTarget(undefined)}>取消</Button>
          <Button variant="default" disabled={disabled} loading={deletion.isPending} loadingLabel="删除中…"
            onClick={confirm}>确认删除</Button>
        </div>
      </DialogContent>
    </Dialog>
  </aside>;
}
