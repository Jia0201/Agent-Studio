import { useQuery } from '@tanstack/react-query';
import { ArrowRight, Bot } from 'lucide-react';
import { agentHref, commitStudioLocation } from '@/router';
import { api } from '@/shared/api/client';
import { Button, StudioQueryError } from '@/shared/ui';
import { NameText } from '@/shared/ui/NameText';
import { basePath, message, useScopeKey } from './api';

type Binding = {
  id: string;
  name: string;
  draft?: { revision: string; current: boolean };
  published?: { version: string; current: boolean };
};

function Mount({ label, current }: { label: string; current?: boolean }) {
  if (current === undefined) return <small>{label}未挂载</small>;
  return <span className={'studio-status studio-status--' + (current ? 'succeeded' : 'failed')}>
    {label} · {current ? '已挂载' : '需重新挂载'}
  </span>;
}

export function BindingsTab({ baseId }: { baseId: string }) {
  const bindings = useQuery({
    queryKey: [...useScopeKey(), 'base', baseId, 'bindings'],
    queryFn: ({ signal }) => api<{ items: Binding[] }>(basePath(baseId) + '/bindings', { signal }),
    retry: false, gcTime: 0, refetchInterval: 5000,
  });
  const refresh = () => bindings.refetch();
  if (bindings.isError) return <StudioQueryError error={message(bindings.error)} retry={refresh} busy={bindings.isFetching}/>;
  if (bindings.isPending) return <div className="studio-empty-inline kb-empty" role="status">正在读取挂载关系…</div>;

  const { items } = bindings.data;
  return <section className="kb-main" aria-label="Agent 挂载">
    <div className="kb-controls">
      <h3>我的 Agent · {items.length}</h3>
      <span className="kb-grow"/>
      <Button onClick={() => commitStudioLocation(agentHref('applications'))}>前往 Agent 操场<ArrowRight/></Button>
    </div>
    {!items.length ? <div className="studio-empty-inline kb-empty">
      <Bot aria-hidden="true"/>
      <strong>当前空间内，你的 Agent 还没有挂载这个知识库</strong>
      <p>在 Agent 操场打开成员配置，为入口成员选择知识库。</p>
    </div> : <>
      <p className="kb-description">在成员配置中修改挂载，保存草稿并重新发布后，线上版本才会更新。</p>
      <table className="kb-list" aria-label="已挂载的 Agent">
        <thead><tr><th>Agent 名称</th><th>当前草稿</th><th>线上版本</th><th>操作</th></tr></thead>
        <tbody>{items.map(({ id, name, draft, published }) => {
          const configure = () => commitStudioLocation(agentHref('member', { application: id }, 'P04'));
          return <tr key={id}>
            <td><button type="button" className="kb-list-name" onClick={configure} aria-label={name}>
              <Bot aria-hidden="true"/><NameText name={name} focusable={false}/>
            </button></td>
            <td><Mount label={draft ? '草稿 v' + draft.revision : '草稿'} current={draft?.current}/></td>
            <td><Mount label={published ? '线上 v' + published.version : '线上'} current={published?.current}/></td>
            <td><Button variant="ghost" size="sm" aria-label={'配置挂载 · ' + name} onClick={configure}>
              配置挂载<ArrowRight/>
            </Button></td>
          </tr>;
        })}</tbody>
      </table>
    </>}
  </section>;
}
