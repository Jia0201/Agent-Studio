import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api } from '@/shared/api/client';
import { workbenchScope } from '@/shared/api/workbenchServices';
import { currentSearchParams, currentPathname, commitStudioLocation } from '@/router';
import { defaultPageSize } from '@/shared/ui/DirectoryPagination';
import { listEvalExperiments, listEvalSuites } from '@/features/agents/eval/client';

export type Application = {id:string; name:string; goal?:string; publishedVersion?:number | null};
export type Mode = 'agents' | 'skills' | 'agent-sets' | 'skill-sets' | 'templates' | 'knowledge-sets';
export type Destination = {mode:Mode; agent?:string; suite?:string; report?:string; action?:string};
export type Navigate = (page:Destination, replace?:boolean) => void;

function readLocation(embedded?:string):Destination {
  if (embedded) return {mode:'agents', agent:embedded};
  const query = currentSearchParams();
  const page = currentPathname().split('/')[2];
  const mode = page==='datasets' ? (query.get('kind')==='skill' ? 'skill-sets' : query.get('kind')==='knowledge' ? 'knowledge-sets' : 'agent-sets')
    : page==='templates'||query.get('mode')==='templates' ? 'templates' : query.get('mode')==='skills' ? 'skills' : 'agents';
  return {mode, agent:query.get('agent') ?? '', suite:query.get('suite') ?? '',
    report:query.get('report') ?? '', action:query.get('action') ?? ''};
}

export function useEvaluationLocation(embedded?:string) {
  const [route,setRoute] = useState(()=>readLocation(embedded));
  const navigate:Navigate = (page,replace=false) => {
    if (embedded || !currentPathname().startsWith('/evaluations')) return setRoute(page);
    const {mode,...values} = page;
    const query = new URLSearchParams();
    for (const [key,value] of Object.entries(values)) if (value) query.set(key,value);
    if (mode==='skills') query.set('mode','skills');
    if (mode.endsWith('-sets')) query.set('kind',mode.split('-')[0]);
    const path = mode==='templates' ? '/templates' : mode.endsWith('-sets') ? '/datasets' : '';
    const url = '/evaluations' + path + (query.size ? '?' + query : '');
    commitStudioLocation(url,replace);
  };
  return {route,navigate};
}

export async function applicationList(signal:AbortSignal) {
  const items:Application[] = [];
  const cursors = new Set<string>();
  let cursor = '';
  do {
    const response:{items:Application[];nextCursor?:string} = await api(
      '/agent-applications' + (cursor ? '?cursor=' + encodeURIComponent(cursor) : ''), {signal});
    items.push(...(Array.isArray(response) ? response : response.items));
    cursor = response.nextCursor ?? '';
    if (cursor && cursors.has(cursor)) throw new Error('智能体列表分页异常。');
    cursors.add(cursor);
  } while (cursor);
  return items;
}

export function useEvaluationDirectory(route:Destination, fixed?:string) {
  const scope = workbenchScope(useQueryClient());
  const enabled = route.mode==='agents' || route.mode==='agent-sets';
  const applications = useQuery({
    queryKey:['eval-center-applications', ...scope], queryFn:({signal})=>applicationList(signal),
    enabled:!fixed && (enabled || route.mode==='templates'), retry:false,
  });
  const apps:Application[] = fixed ? [{id:fixed,name:'当前智能体'}] : applications.isSuccess ? applications.data : [];
  const filter = fixed || route.agent;
  const suites = useQuery({
    queryKey:['studio-eval-suites',...scope,filter || 'all'],
    queryFn:()=>listEvalSuites(filter),enabled,retry:false,
  });
  const experiments = useQuery({
    queryKey:['studio-eval-experiments',...scope,filter || 'all'],
    queryFn:()=>listEvalExperiments(filter),enabled,retry:false,
  });
  const suiteList = (suites.isSuccess ? suites.data.items : []).filter(s=>!filter || s.application_id===filter);
  const reports = (experiments.isSuccess ? experiments.data.items : []).filter(e=>!filter || e.application_id===filter);
  const selected = suiteList.find(s=>s.id===route.suite);
  const requested = filter || selected?.application_id;
  const assigned=new Set(suiteList.map(s=>s.application_id));
  const preferred=route.mode==='agents' && !route.action ? apps.find(a=>a.publishedVersion && assigned.has(a.id)) : undefined;
  const app = requested ? apps.find(a=>a.id===requested) : preferred ?? apps[0];
  const error = (enabled ? suites.error ?? experiments.error : null) ?? applications.error;
  const retry = () => Promise.all([suites.isError && suites.refetch(),experiments.isError && experiments.refetch(),
    applications.isError && applications.refetch()]);
  return {applications,apps,app,suites,suiteList,selected,reports,experiments,error,retry};
}

export function useRows<T>(rows:T[], searchText:(row:T)=>string,preferredIndex=0) {
  const [term,setTerm] = useState('');
  const [page,setPage] = useState<number>();
  const [size,setSize] = useState(defaultPageSize);
  const match = term.trim().toLocaleLowerCase();
  const all = match ? rows.filter(row=>searchText(row).toLocaleLowerCase().includes(match)) : rows;
  const initial = 1+Math.floor(Math.max(0,preferredIndex)/size);
  const current = Math.min(page??initial,Math.max(1,Math.ceil(all.length/size)));
  return {term,search:(value:string)=>{setTerm(value);setPage(1);},
    items:all.slice((current-1)*size,current*size),
    paging:{total:all.length,page:current,pageSize:size,onPage:setPage,onPageSize:(s:number)=>{setSize(s);setPage(1);}}};
}
