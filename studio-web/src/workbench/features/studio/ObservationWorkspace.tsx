import {useEffect,useRef,useState,type ReactNode} from 'react';
import {useIsFetching,useQuery} from '@tanstack/react-query';
import {RefreshCw,Search} from 'lucide-react';
import {Button,Input,Select} from '../../../workbench-ui';
import {api} from '../../api';
import {commitStudioLocation,type ObservationTab,type StudioLocation} from '../../routes';
import {OfficialDebug} from './OfficialDebug';
import {StudioRunsTable} from './StudioHome';
import {StudioQueryError} from './StudioDirectory';
import type {StudioActivity} from './contracts';

type RecordOptions={embedded:boolean;active:boolean;toolbarHost:HTMLElement|null;refreshSignal:number};
const paths:Record<ObservationTab,string>={agents:'#/observability',debug:'#/observability/debug',models:'#/observability/history',usage:'#/observability/usage'};
export function ObservationWorkspace({active,location,onHref,records}:{active:boolean;location:StudioLocation;onHref:(href:string)=>void;records:(route:'history'|'usage',options:RecordOptions)=>ReactNode}) {
 const tab=location.observationTab??'agents';
 const [debugBusy,setDebugBusy]=useState(false);
 const queryBusy=useIsFetching({predicate:query=>tab==='models'?['conversations','experiments','usage'].includes(String(query.queryKey[0])):tab==='usage'?query.queryKey[0]==='usage':false});
 const [controls,setControls]=useState<HTMLDivElement|null>(null),[refresh,setRefresh]=useState(0),[visited,setVisited]=useState<Set<ObservationTab>>(()=>new Set([tab]));
 const links=useRef({...paths});
 useEffect(()=>{if(active){links.current[tab]=location.href;setVisited(previous=>new Set([...previous,tab]));}},[active,tab,location.href]);
 const change=(next:ObservationTab)=>onHref(links.current[next]);
 const overview=useQuery({queryKey:['studio-overview','activity'],queryFn:()=>api<StudioActivity>('/studio/overview?section=activity'),enabled:active&&tab==='agents'});
 const refreshing=tab==='agents'?overview.isFetching:tab==='debug'?debugBusy:queryBusy>0;
 const [agentFilters,setAgentFilters]=useState(()=>new URLSearchParams(tab==='agents'?location.href.split('?')[1]:''));
 useEffect(()=>{if(active&&tab==='agents')setAgentFilters(new URLSearchParams(location.href.split('?')[1]));},[active,tab,location.href]);
 const search=agentFilters.get('q')??'',status=agentFilters.get('status')??'all',application=agentFilters.get('application')??'';
 const filter=(name:string,value:string)=>{const query=new URLSearchParams(agentFilters);if(value&&value!=='all')query.set(name,value);else query.delete(name);query.delete('page');commitStudioLocation(paths.agents+(query.size?'?'+query:''),true);};
 const items=(overview.data?.recentRuns??[]).filter(item=>(status==='all'||item.status===status)&&(!application||item.applicationId===application)&&`${item.applicationName} ${item.input} ${item.id}`.toLowerCase().includes(search.toLowerCase()));
 const page=Math.max(0,Math.min(Number(agentFilters.get('page')??0)||0,Math.ceil(items.length/20)-1)),applications=[...new Map((overview.data?.recentRuns??[]).map(run=>[run.applicationId,run.applicationName])).entries()];
 const paginate=(next:number)=>{const q=new URLSearchParams(agentFilters);q.set('page',String(next));onHref(paths.agents+'?'+q);};
 const go=(href:string)=>{links.current.agents=location.href;links.current.debug=href;onHref(href);};
 return <section className="ob-workspace" hidden={!active}>
  <header className="ob-toolbar"><nav className="ob-tabs" aria-label="观测中心标签" role="tablist">{([['agents','Agent 运行'],['debug','Debug'],['models','模型记录'],['usage','模型统计']] as const).map(([id,label])=><Button key={id} role="tab" aria-selected={tab===id} variant="ghost" onClick={()=>change(id)}>{label}</Button>)}</nav>
   <div className="ob-current-controls" ref={setControls}>{tab==='agents'&&<><Select aria-label="运行状态" value={status} onValueChange={value=>filter('status',value)}><option value="all">全部状态</option>{[['running','运行中'],['succeeded','已完成'],['failed','失败'],['unknown','结果未知'],['cancelled','已停止'],['timed_out','已超时']].map(([id,label])=><option key={id} value={id}>{label}</option>)}</Select><Select aria-label="筛选智能体" value={application} onValueChange={value=>filter('application',value)}><option value="">全部智能体</option>{applications.map(([id,name])=><option key={id} value={id}>{name}</option>)}</Select><label className="studio-search-field"><Search/><Input aria-label="搜索运行" placeholder="搜索任务、Agent 或 Run ID" value={search} onChange={event=>filter('q',event.target.value)}/></label></>}</div>
   <Button loading={refreshing} loadingLabel="刷新中…" aria-label="刷新观测中心" onClick={()=>{setRefresh(n=>n+1);if(tab==='agents')void overview.refetch();}}><RefreshCw/>刷新</Button>
  </header>
  <div className="ob-content">
   <div className="ob-tab-body" hidden={tab!=='agents'}><div className="studio-directory-scroll">{overview.data?.recentRunsError&&<p role="alert" className="studio-inline-alert">{overview.data.recentRunsError}</p>}{overview.data?.recentRunsScope?.complete===false&&items.length>0&&<p role="status" className="studio-muted">以下为已读取的运行记录，部分记录尚未完整返回。</p>}{overview.isPending?<p role="status">正在读取运行记录…</p>:overview.isError?<StudioQueryError error={overview.error} retry={()=>void overview.refetch()}/>:items.length?<><StudioRunsTable runs={items.slice(page*20,page*20+20)} onHref={go}/><div className="studio-pagination"><span>共 {items.length} 项</span><div><Button disabled={page===0} onClick={()=>paginate(page-1)}>上一页</Button><span>{page+1} / {Math.max(1,Math.ceil(items.length/20))}</span><Button disabled={(page+1)*20>=items.length} onClick={()=>paginate(page+1)}>下一页</Button></div></div></>:<div className="studio-empty-inline">{search||status!=='all'||application?'没有符合条件的运行':'暂无运行记录'}</div>}</div></div>
   {(visited.has('debug')||tab==='debug')&&<div className="ob-tab-body" hidden={tab!=='debug'}><OfficialDebug onBusyChange={setDebugBusy} embedded active={active&&tab==='debug'} refreshSignal={refresh} onHref={onHref}/></div>}
   {(visited.has('models')||tab==='models')&&<div className="ob-tab-body" hidden={tab!=='models'}>{records('history',{embedded:true,active:active&&tab==='models',toolbarHost:controls,refreshSignal:refresh})}</div>}
   {(visited.has('usage')||tab==='usage')&&<div className="ob-tab-body" hidden={tab!=='usage'}>{records('usage',{embedded:true,active:active&&tab==='usage',toolbarHost:controls,refreshSignal:refresh})}</div>}
  </div>
 </section>;
}
