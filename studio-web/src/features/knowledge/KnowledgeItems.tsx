import { useId } from 'react';
import { ArrowRight, FileCode2, FileImage, FileSpreadsheet, FileText, Pencil, Presentation, Trash2, Upload } from 'lucide-react';
import { Button, Tooltip } from '@/shared/ui';
import { NameText } from '@/shared/ui/NameText';
import { maintenance, scopeLabel, type Base, type Usage } from './api';

export function ModelUsage({usage,compact = false}:{usage?:Usage; compact?:boolean}) {
  if (!usage) return null;
  const {calls,tokens,reported,elapsedMs} = usage;
  if (!calls) return <small className="kb-model-usage">未调用模型</small>;
  const amount = tokens.toLocaleString('zh-CN') + ' Token';
  const total = !reported ? '供应商未报告 Token 数' : reported < calls
    ? '仅 ' + reported + ' / ' + calls + ' 次调用报告用量，已报告 ' + amount + '，总量未知'
    : amount;
  const info = '模型调用 ' + calls + ' 次 · 累计耗时 ' + elapsedMs.toLocaleString('zh-CN') + ' ms · ' + total;
  if (!compact) return <small className="kb-model-usage">{info}</small>;
  return <Tooltip content={info}>
    <small className="kb-model-usage kb-model-usage-compact" tabIndex={0} aria-label={info}>
      {calls} 次 · {!reported ? '用量未报告' : reported < calls ? '部分用量' : amount}
    </small>
  </Tooltip>;
}

export function time(value: number) {
  return new Date(value).toLocaleString('zh-CN', {month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit'});
}

// Use the same cover in both views and in the workspace, independent of sorting.
export function BookIcon({id}: {id:string}) {
  const paint = useId();
  const cover = ['blue', 'violet', 'teal', 'amber'][parseInt(id.slice(-2), 16) % 4];
  return <svg className="kb-book" data-cover={cover} viewBox="0 0 36 36" aria-hidden="true">
    <defs>
      <linearGradient id={paint} x1="0" y1="0" x2=".5" y2="1">
        <stop stopColor="var(--book-light)"/>
        <stop offset="1" stopColor="var(--book-dark)"/>
      </linearGradient>
    </defs>
    <g transform="rotate(-8 18 18)">
      <rect x="5" y="4" width="26" height="29" rx="5" fill="var(--book-dark)"/>
      <rect x="7" y="23" width="23" height="8" rx="3" fill="white"/>
      <path d="M10 29H28" stroke="var(--book-light)" strokeWidth="1" opacity=".6"/>
      <path d="M5 28V8Q5 3 10 3H27Q31 3 31 7V26H10Q7 26 5 28" fill={'url(#'+paint+')'}/>
      <path d="M10 3V26" stroke="white" opacity=".33"/>
      <path d="M21 3H26V13L23.5 11L21 13Z" fill="#ffe69e"/>
      <path d="M15 16H25M15 20H21" stroke="white" strokeWidth="2" strokeLinecap="round"/>
    </g>
  </svg>;
}

export function DocumentIcon({name}: {name:string}) {
  const ext = name.split('.').pop()?.toLowerCase();
  const Icon = /\.(png|jpe?g)$/i.test(name) ? FileImage : /\.(csv|xlsx?)$/i.test(name) ? FileSpreadsheet :
    /\.pptx?$/i.test(name) ? Presentation : /\.(md|markdown)$/i.test(name) ? FileCode2 : FileText;
  return <span className="kb-doc-icon" data-format={ext} aria-hidden="true"><Icon/></span>;
}

export function Permission({base}: {base:Base}) {
  return base.canManage ? <span className="studio-status studio-status--succeeded">可管理</span> :
    <Tooltip content={maintenance}><span className="studio-status kb-readonly" aria-label={'只读。' + maintenance} tabIndex={0}>只读</span></Tooltip>;
}

const shortcuts = [
  ['upload', '导入文档', Upload],
  ['edit', '编辑知识库', Pencil],
  ['delete', '删除知识库', Trash2],
] as const;
export type BaseAction = {id:string; action:typeof shortcuts[number][0]};
type Props = {items: Base[]; view:'cards'|'list'; onOpen:(id:string)=>void; onManage:(target:BaseAction)=>void};

function Shortcuts({base, onManage}: {base:Base; onManage:Props['onManage']}) {
  if (!base.canManage) return null;
  return <div className="studio-card-quick-actions" role="group" aria-label={base.name + ' 快捷操作'}>
    {shortcuts.map(([action, label, Icon]) => <Tooltip key={action} content={label}>
      <button type="button" className={'studio-card-icon-btn' + (action === 'delete' ? ' studio-card-icon-btn--danger' : '')}
        aria-label={label + ' · ' + base.name} onClick={() => onManage({id:base.id, action})}><Icon/></button>
    </Tooltip>)}
  </div>;
}

export function KnowledgeItems({items, view, onOpen, onManage}: Props) {
  if (view === 'list') return <table className="kb-list" aria-label="知识库列表">
    <thead><tr>
      <th>知识库名称</th><th>文档与检索</th><th>可见范围</th><th>权限</th><th>更新时间</th><th>操作</th>
    </tr></thead>
    <tbody>{items.map(base => <tr key={base.id}>
      <td><button className="kb-list-name" onClick={() => onOpen(base.id)}>
        <BookIcon id={base.id}/><NameText name={base.name} focusable={false}/>
      </button></td>
      <td>{base.documentCount} 份文档 · 混合检索</td>
      <td>{scopeLabel(base)}</td>
      <td><Permission base={base}/></td>
      <td>{time(base.updatedAt)}</td>
      <td><div className="kb-list-actions">
        <Shortcuts base={base} onManage={onManage}/>
        <Button variant="ghost" size="sm" onClick={() => onOpen(base.id)}>查看详情<ArrowRight/></Button>
      </div></td>
    </tr>)}</tbody>
  </table>;

  return <div className="studio-app-grid">
    {items.map(base => <article className="studio-app-card" key={base.id} onClick={event => {
      if ((event.target as Element).closest('button, a, p, time, [tabindex], .studio-card-quick-actions')) return;
      onOpen(base.id);
    }}>
      <div className="studio-card-heading">
        <div className="studio-card-identity">
          <BookIcon id={base.id}/>
          <div className="studio-card-title-wrap">
            <h2>
              <button className="kb-card-name" onClick={() => onOpen(base.id)} aria-label={base.name}>
                <NameText name={base.name} focusable={false}/>
              </button>
            </h2>
            <div className="studio-card-sub">{base.documentCount} 份文档 · {scopeLabel(base)}</div>
          </div>
        </div>
        <Permission base={base}/>
      </div>
      <p title={base.description || undefined}>{base.description || '暂无描述'}</p>
      <footer className="directory-card-footer directory-card-footer--timed">
        <time className="kb-card-updated" title="更新时间" dateTime={new Date(base.updatedAt).toISOString()}>
          <span className="sr-only">更新于 </span>{time(base.updatedAt)}
        </time>
        <div className="kb-list-actions">
          <Shortcuts base={base} onManage={onManage}/>
          <Button className="studio-card-open-btn" variant="ghost" aria-label={'查看详情 · ' + base.name}
            onClick={() => onOpen(base.id)}>查看详情<ArrowRight/></Button>
        </div>
      </footer>
    </article>)}
  </div>;
}
