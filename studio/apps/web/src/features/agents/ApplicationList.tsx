import { useMemo, useState } from 'react';
import { Link2, Plus, Search } from 'lucide-react';
import { AgentAvatar } from './AgentIconPicker';
import { Select } from '../../../../../packages/ui';
import { formatDate } from '../../api';
import type { AgentApplicationSummary, DataState } from './types';
import { AgentDataState, AgentSkeleton } from './AgentState';

export function AgentApplicationList({ state, applications, query, onQueryChange, onCreate, onOpen, onRetry, error }: {
  state: DataState; applications: AgentApplicationSummary[]; query: string; onQueryChange: (value: string) => void;
  onCreate: () => void; onOpen: (id: string) => void; onRetry?: () => void; error?:string;
}) {
  const [source,setSource]=useState('all'),[status,setStatus]=useState('all'),[sort,setSort]=useState('updated');
  const items=useMemo(()=>applications.filter(app=>(source==='all'||(source==='platform'?app.source!=='external':app.source===source))&&(status==='all'||(app.status==='draft'?'pending_publish':app.status)===status)&&`${app.name} ${app.goal??''}`.toLocaleLowerCase().includes(query.toLocaleLowerCase())).sort((a,b)=>sort==='name'?a.name.localeCompare(b.name,'zh'):b.updatedAt.localeCompare(a.updatedAt)),[applications,query,source,status,sort]);
  return <div className="as-page">
    <div className="as-toolbar as-app-filters">
      <div className="as-segment" role="group" aria-label="应用来源">{[['all','全部'],['platform','平台创建'],['external','外部接入']].map(([value,label])=><button key={value} type="button" className={source===value?'is-active':''} onClick={()=>setSource(value)}>{label}</button>)}</div>
      <label className="as-search"><Search aria-hidden="true"/><span className="sr-only">搜索应用</span><input value={query} onChange={event=>onQueryChange(event.target.value)} placeholder="搜索应用名称或业务目标"/></label>
      <Select aria-label="应用状态" value={status} onValueChange={setStatus}><option value="all">全部状态</option><option value="pending_publish">等待发布</option><option value="published">已发布</option><option value="archived">已归档</option></Select>
      <Select aria-label="应用排序" value={sort} onValueChange={setSort}><option value="updated">最近更新</option><option value="name">名称顺序</option></Select>
    </div>
    <div className="as-page__scroll">
      {state==='loading'&&<AgentSkeleton rows={3}/>}
      {state==='error'&&<AgentDataState state="error" title="应用加载失败" description={error||'未能读取当前账户可访问的应用。'} action={onRetry?{label:'重新加载',onClick:onRetry}:undefined}/>}
      {(state==='empty'||state==='ready')&&(items.length?<><div className="as-card-grid">{items.map(application=><button type="button" className="as-app-card" key={application.id} onClick={()=>onOpen(application.id)}><span className="as-app-card__top"><span className="as-app-card__icon">{application.source==='external'?<Link2 aria-hidden="true"/>:<AgentAvatar icon={application.icon}/>}</span><span className="as-status">{application.source==='external'?'外部接入':application.memberCount===1?'单 Agent':'多 Agent'}</span></span><strong>{application.name}</strong><span className="as-app-card__goal">{application.goal||'未填写应用目标'}</span><span className="as-app-card__meta"><span>{application.memberCount==null?'成员未提供':`${application.memberCount} 个成员`}</span><time dateTime={application.updatedAt}>{formatDate(application.updatedAt)}</time></span><span className="as-app-card__footer"><span>{application.publishedVersion?`正式版 v${application.publishedVersion}`:'尚未发布'}</span><span className="as-status">{application.status==='archived'?'已归档':application.status==='published'?'已发布':'等待发布'}</span></span></button>)}</div><div className="as-list-count">{items.length} 个应用 · 当前工作空间</div></>:<AgentDataState state="empty" title={applications.length?'没有匹配的应用':'开始你的第一个业务 POC'} description={applications.length?'尝试其他关键词，或清除当前筛选。':'模型实验可以独立使用，也可以先创建一个 Agent 应用。'} action={applications.length?{label:'清除筛选',onClick:()=>{setSource('all');setStatus('all');onQueryChange('');}}:{label:'创建应用',onClick:onCreate,icon:<Plus aria-hidden="true"/>}}/>)}
      <section className="as-panel as-recent-runs"><header><h3>最近运行</h3><span className="as-muted">真实运行记录</span></header><div className="as-muted as-panel-empty">进入应用的调试或运行记录，查看已持久化的真实运行。</div></section>
    </div>
  </div>;
}
