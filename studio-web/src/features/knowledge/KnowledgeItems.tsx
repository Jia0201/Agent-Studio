import { useId } from 'react';
import { ArrowRight, FileCode2, FileSpreadsheet, FileText } from 'lucide-react';
import { Button } from '@/shared/ui';
import { NameText } from '@/shared/ui/NameText';
import type { Base } from './api';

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
  const Icon = ext === 'csv' ? FileSpreadsheet : ext === 'md' ? FileCode2 : FileText;
  return <span className="kb-doc-icon" data-format={ext} aria-hidden="true"><Icon/></span>;
}

export function Permission({base}: {base:Base}) {
  return <span className={base.canManage ? 'studio-status studio-status--succeeded' : 'studio-status'}>
    {base.canManage ? '可管理' : '只读'}
  </span>;
}

type Props = {items: Base[]; view:'cards'|'list'; onOpen:(id:string)=>void};

export function KnowledgeItems({items, view, onOpen}: Props) {
  if (view === 'list') return <table className="kb-list" aria-label="知识库列表">
    <thead><tr>
      <th>知识库名称</th><th>文档与检索</th><th>可见范围</th><th>权限</th><th>更新时间</th><th>操作</th>
    </tr></thead>
    <tbody>{items.map(base => <tr key={base.id}>
      <td><button className="kb-list-name" onClick={() => onOpen(base.id)}>
        <BookIcon id={base.id}/><NameText name={base.name} focusable={false}/>
      </button></td>
      <td>{base.documentCount} 份文档 · 混合检索</td>
      <td>全租户可读</td>
      <td><Permission base={base}/></td>
      <td>{time(base.updatedAt)}</td>
      <td><Button variant="ghost" size="sm" onClick={() => onOpen(base.id)}>查看详情<ArrowRight/></Button></td>
    </tr>)}</tbody>
  </table>;

  return <div className="studio-app-grid">
    {items.map(base => <article className="studio-app-card" key={base.id}>
      <div className="studio-card-heading">
        <div className="studio-card-identity">
          <BookIcon id={base.id}/>
          <div className="studio-card-title-wrap">
            <h2>
              <button className="kb-card-name" onClick={() => onOpen(base.id)} aria-label={base.name}>
                <NameText name={base.name} focusable={false}/>
              </button>
            </h2>
            <div className="studio-card-sub">{base.documentCount} 份文档 · 全租户可读</div>
          </div>
        </div>
        <Permission base={base}/>
      </div>
      <p title={base.description || undefined}>{base.description || '暂无描述'}</p>
      <footer>
        <span>更新于 {time(base.updatedAt)}</span>
        <Button className="studio-card-open-btn" variant="ghost" aria-label={'查看详情 · ' + base.name}
          onClick={() => onOpen(base.id)}>查看详情<ArrowRight/></Button>
      </footer>
    </article>)}
  </div>;
}
