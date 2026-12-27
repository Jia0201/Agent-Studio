import { useState, type ReactNode } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { X } from 'lucide-react';
import { api, ApiError, formatDate } from '@/shared/api/client';
import { workbenchScope } from '@/shared/api/workbenchServices';
import { Button, Dialog, DialogClose, DialogContent, DialogTitle, StudioQueryError } from '@/shared/ui';
import { DirectoryPagination, defaultPageSize } from '@/shared/ui/DirectoryPagination';
import { sessionsPath, type SessionIndex } from './session';
import type { Builder } from './useBuilder';
import './history.css';

type HistoryPage = Pick<SessionIndex, 'items'> & {page: number; pageSize: number; total: number};

async function readHistory(page: number, pageSize: number, signal: AbortSignal) {
  const params = new URLSearchParams({page: String(page), pageSize: String(pageSize)});
  const data = await api<HistoryPage>(sessionsPath + '/history?' + params, {signal, cache: 'no-store'});
  if (data?.page !== page || data.pageSize !== pageSize || !Number.isSafeInteger(data.total) || data.total < 0
      || !Array.isArray(data.items) || data.items.length > pageSize
      || data.items.some(item => !item || typeof item.id !== 'string' || !/^[a-zA-Z0-9_-]{1,64}$/.test(item.id)
        || typeof item.name !== 'string' || typeof item.updatedAt !== 'string' || !Number.isFinite(Date.parse(item.updatedAt))))
    throw new Error('会话历史读取失败，请重试。');
  return data;
}

// Keep pagination when the home composer is replaced by the conversation pane.
export function BuilderHistory({ active, builder, children }: {active: boolean; builder: Builder; children: ReactNode}) {
  const [open, setOpen] = useState(false);
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(defaultPageSize);
  const client = useQueryClient();
  const history = useQuery({
    queryKey: ['agent-builder', 'history', ...workbenchScope(client), page, pageSize],
    queryFn: ({signal}) => readHistory(page, pageSize, signal),
    enabled: active && open,
    staleTime: 0,
    retry: false,
    refetchOnWindowFocus: false,
  });
  const {data, error, isFetching} = history;
  const files = builder.files;
  const blocked = files.reading || files.files.length > 0;
  const selected = builder.session?.id;
  function choose(id: string) {
    if (id !== selected && (!builder.canLeave || blocked)) return;
    setOpen(false);
    if (id !== selected) void builder.openSession(id);
  }
  return <Dialog open={active && open} onOpenChange={setOpen}>
    {children}
    <DialogContent className="ab-history" aria-describedby={undefined}>
      <header>
        <DialogTitle>创建会话历史</DialogTitle>
        <DialogClose asChild>
          <Button variant="ghost" size="icon" aria-label="关闭创建会话历史"><X/></Button>
        </DialogClose>
      </header>
      {blocked && <p role="status">切换前请先发送或移除当前附件。</p>}
      <div className="ab-history-list" key={page + '-' + pageSize} aria-busy={isFetching}>
        {error instanceof ApiError && error.status === 403 ? <p role="alert">无权查看创建会话历史</p>
          : error ? <StudioQueryError error={error} busy={isFetching} retry={() => history.refetch()}/>
          : !data ? <p role="status">正在读取会话…</p>
          : !data.items.length ? <p role="status">{page === 1 ? '暂无创建会话' : '本页暂无会话'}</p>
          : data.items.map(item =>
            <button key={item.id} type="button" aria-current={item.id === selected}
              disabled={item.id !== selected && (blocked || !builder.canLeave)}
              onClick={() => choose(item.id)}>
              <span>{item.name || '新建 Agent'}</span>
              <time dateTime={item.updatedAt}>{formatDate(item.updatedAt)}</time>
            </button>)}
      </div>
      {data && !error && <DirectoryPagination label="创建会话" total={data.total} page={page} pageSize={pageSize}
        onPage={setPage} onPageSize={size => { setPage(1); setPageSize(size); }} loading={isFetching}/>}
    </DialogContent>
  </Dialog>;
}
