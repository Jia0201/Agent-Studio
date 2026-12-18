import { useEffect, useRef, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Check, ChevronLeft, ChevronRight, Copy, Trash2, X } from 'lucide-react';
import { ApiError, formatDate, type Actor } from '@/shared/api/client';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle } from '@/shared/ui';
import { deleteDebugSession, listDebugSessions, readDebugSession, type DebugSession, type SessionPage } from '../lib/debugSessions';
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

function sessionTitle(session: DebugSession) {
  const title = session.title.trim();
  if (title && title !== '未命名会话') return title;
  const time = new Date(session.createdAt).toLocaleTimeString('zh-CN', { hour12: false });
  return '会话 ' + time + ' · ' + session.sessionId.slice(-4);
}

function traceOf(session: DebugSession) {
  return session.lastRunId && typeof session.traceId === 'string' && /^[a-f0-9]{32}$/.test(session.traceId)
    ? session.traceId : null;
}

function deleteReason(session: DebugSession) {
  if (session.deleteBlockedReason === 'SESSION_ACTIVE') return '会话运行中，结束后才能删除。';
  if (session.canDelete !== true || session.deleteBlockedReason) return '会话状态待核实，请先打开会话查看运行状态。';
  return '';
}

type SessionActionsProps = {
  session: DebugSession;
  busy: boolean;
  disabled?: boolean;
  resolve: (item: DebugSession, signal: AbortSignal) => Promise<DebugSession | undefined>;
  confirm: (item: DebugSession) => void;
};

function SessionActions({ session, busy, disabled, resolve, confirm }: SessionActionsProps) {
  const request = useRef<AbortController | null>(null);
  const [loading, setLoading] = useState(false);
  const [unavailable, setUnavailable] = useState(false);
  const [notice, setNotice] = useState('');
  const [feedback, setFeedback] = useState<{ mode: 'copied' | 'manual'; trace: string }>();
  const trace = traceOf(session);
  const pending = session.summaryPending === true;
  const reason = deleteReason(session);
  const checking = loading || unavailable;
  useEffect(() => () => request.current?.abort(), []);
  useEffect(() => {
    if (feedback?.mode !== 'copied') return;
    const timer = setTimeout(() => setFeedback(undefined), 1800);
    return () => clearTimeout(timer);
  }, [feedback]);

  async function actOnSession(action: 'copy' | 'delete') {
    if (request.current || checking) return;
    setNotice('');
    setFeedback(undefined);
    let current = session;
    if (pending) {
      const controller = new AbortController();
      request.current = controller;
      setLoading(true);
      try {
        const summary = await resolve(session, controller.signal);
        if (!summary || controller.signal.aborted) return;
        if (summary.summaryPending) {
          setUnavailable(true);
          setNotice('尚未取得完整记录，请先打开会话核实。');
          return;
        }
        current = summary;
      } catch (error) {
        if (controller.signal.aborted) return;
        if (error instanceof ApiError && [401, 403, 404].includes(error.status)) {
          setUnavailable(true);
          setNotice(error.status === 401 ? '登录已过期，请重新登录。' : '会话已不存在或你无权访问。');
        } else setNotice('未能读取会话信息，请稍后重试。');
        return;
      } finally {
        request.current = null;
        setLoading(false);
      }
    }
    if (action === 'delete') {
      const warning = deleteReason(current);
      if (warning) setNotice(warning);
      else confirm(current);
      return;
    }
    const value = traceOf(current);
    if (!value) {
      setNotice('最近一轮尚未采集到 Trace ID。');
      return;
    }
    try {
      await navigator.clipboard.writeText(value);
      setFeedback({ mode: 'copied', trace: value });
    } catch {
      setFeedback({ mode: 'manual', trace: value });
    }
  }

  return <>
    <button type="button" className="as-icon-button" aria-label="复制 Trace ID" disabled={checking || (!pending && !trace)}
      title={pending || trace ? '复制最近一轮的 Trace ID' : '最近一轮尚未采集到 Trace ID'}
      onClick={() => void actOnSession('copy')}>
      {feedback?.mode === 'copied' && feedback.trace === trace ? <Check aria-hidden="true"/> : <Copy aria-hidden="true"/>}
    </button>
    <button className="as-icon-button as-history-delete" type="button" aria-label="删除会话"
      title={pending ? '检查会话后删除' : reason || '删除会话'}
      disabled={checking || disabled || busy || (!pending && !!reason)}
      onClick={() => void actOnSession('delete')}><Trash2 aria-hidden="true"/></button>
    {loading && <span role="status" className="as-history-manual">正在核实会话…</span>}
    {notice && <span role="alert" className="as-history-manual">{notice}</span>}
    {feedback?.mode === 'copied' && feedback.trace === trace && <span role="status" className="sr-only">Trace ID 已复制</span>}
    {feedback?.mode === 'manual' && feedback.trace === trace && <label className="as-history-manual">
      请手动复制 Trace ID
      <input readOnly value={feedback.trace} onFocus={e => e.currentTarget.select()}/>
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
  const pageKey = [...scopeKey, page];
  const history = useQuery({
    queryKey: pageKey,
    queryFn: ({signal}) => listDebugSessions(applicationId, page, signal, deploymentId),
    retry: false,
  });
  async function resolveSummary(item: DebugSession, signal: AbortSignal) {
    const summary = await readDebugSession(applicationId, item.sessionId, signal, deploymentId);
    if (signal.aborted) return;
    const current = client.getQueryData<SessionPage>(pageKey);
    // A newer list response, account change or page switch must win over a late summary.
    if (!current?.items.includes(item)) return;
    client.setQueryData<SessionPage>(pageKey, {
      ...current, items: current.items.map(row => row === item ? summary : row),
    });
    return summary;
  }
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
            const title = sessionTitle(item);
            return <li key={item.sessionId}>
              <button type="button" className="as-history-select" aria-label={'打开会话 ' + title} title={title}
                aria-current={item.sessionId === sessionId ? 'true' : undefined}
                disabled={blocked} onClick={() => onSelect(item.sessionId, item.lastRunId)}>
                <span>{title}</span>
                <time dateTime={item.updatedAt}>{formatDate(item.updatedAt)}</time>
              </button>
              <SessionActions session={item} resolve={resolveSummary} confirm={summary => setTarget(current => current ?? summary)}
                disabled={blocked} busy={history.isFetching || !!target}/>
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
          删除后，「{target && sessionTitle(target)}」将从历史列表移除，无法继续对话。审计记录仍会保留。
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
