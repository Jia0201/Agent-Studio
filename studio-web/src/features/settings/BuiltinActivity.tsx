import { useRef, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Clock3 } from 'lucide-react';
import { ApiError } from '@/shared/api/client';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle, ErrorMessage, StudioQueryError } from '@/shared/ui';
import { DirectoryPagination, defaultPageSize } from '@/shared/ui/DirectoryPagination';
import { actions, statuses, steps, outcomes, readActivity, type Activity } from './builtinCatalog';

const date = new Intl.DateTimeFormat('zh-CN', {dateStyle: 'short', timeStyle: 'medium', hour12: false});
const clock = new Intl.DateTimeFormat('zh-CN', {timeStyle: 'medium', hour12: false});
const time = (value: string) => date.format(new Date(value));
type Scope = readonly (string | undefined)[];

function ActivityDetail({item, scope}: {item: Activity; scope: Scope}) {
  const query = useQuery({
    queryKey: [...scope, 'activity', item.sessionId, item.action, item.createdAt],
    queryFn: ({signal}) => readActivity(item, signal),
    retry: false, gcTime: 0, staleTime: 0,
  });
  if (query.isPending) return <p role="status">正在读取运行详情…</p>;
  if (query.isError) {
    if (query.error instanceof ApiError) {
      if (query.error.status === 403) return <ErrorMessage message="没有查看此记录的权限。"/>;
      if (query.error.status === 404) return <ErrorMessage message="未找到本次操作的详情。"/>;
      if (query.error.status === 409) return <ErrorMessage message="无法确认本次操作的记录。"/>;
    }
    return <StudioQueryError error="无法读取运行详情。" retry={() => query.refetch()} busy={query.isFetching}/>;
  }
  const detail = query.data;
  return <>
    <dl>
      <div><dt>操作</dt><dd>{actions[detail.action]}</dd></div>
      <div><dt>状态</dt><dd>{statuses[detail.status]}</dd></div>
      <div><dt>开始时间</dt><dd>{time(detail.createdAt)}</dd></div>
      {detail.finishedAt && <div><dt>结束时间</dt><dd>{time(detail.finishedAt)}</dd></div>}
      {detail.result && <div><dt>处理结果</dt><dd>{outcomes[detail.result]}</dd></div>}
      <div><dt>会话 ID</dt><dd>{detail.sessionId}</dd></div>
    </dl>
    {!!detail.steps.length && <>
      <h3>执行步骤</h3>
      <ol>{detail.steps.map(({step, at}, index) => <li key={index}>
        <span>{steps[step]}</span><time dateTime={at} title={at}>{clock.format(new Date(at))}</time>
      </li>)}</ol>
    </>}
  </>;
}

export function BuiltinActivity({items, scope}: {items: Activity[]; scope: Scope}) {
  const [item, setItem] = useState<Activity>();
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(defaultPageSize);
  const trigger = useRef<HTMLButtonElement>(null);
  const list = useRef<HTMLDivElement>(null);
  const current = Math.min(page, Math.max(1, Math.ceil(items.length / pageSize)));
  const rows = items.slice((current - 1) * pageSize, current * pageSize);
  function changePage(next: number) {
    setPage(next);
    if (list.current) list.current.scrollTop = 0;
  }
  function close() {
    setItem(undefined);
    trigger.current?.focus();
  }
  return <details className="builtin-section">
    <summary><Clock3/>运行记录 <small>{items.length} 条</small></summary>
    {!items.length ? <p role="status">暂无运行记录</p> : <>
      <div ref={list} className="builtin-log">
        {rows.map((row, index) => <div className="builtin-activity" key={index}>
          <div><strong>{actions[row.action]}</strong> · {statuses[row.status]}
            <small>会话 {row.sessionId}</small>
          </div>
          <time dateTime={row.createdAt}>{time(row.createdAt)}</time>
          <Button size="sm" variant="ghost" aria-label={'查看详情，' + actions[row.action] + '，' + time(row.createdAt)}
            onClick={event => {trigger.current = event.currentTarget; setItem(row);}}>查看详情</Button>
        </div>)}
      </div>
      {items.length > defaultPageSize && <DirectoryPagination label="运行记录" total={items.length}
        page={current} pageSize={pageSize} onPage={changePage} onPageSize={size => {setPageSize(size); changePage(1);}}/>}
    </>}
    {item && <Dialog open onOpenChange={open => {if (!open) close();}}>
      <DialogContent className="builtin-detail">
        <DialogTitle>运行详情</DialogTitle>
        <DialogDescription>Agent 创建助手 · {actions[item.action]}</DialogDescription>
        <ActivityDetail item={item} scope={scope}/>
        <footer><Button onClick={close}>关闭</Button></footer>
      </DialogContent>
    </Dialog>}
  </details>;
}
