import { NameText } from '@/shared/ui/NameText';
import { useEffect, useRef, useState } from 'react';
import { flushSync } from 'react-dom';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Check, ChevronDown, PanelLeftClose, PanelLeftOpen, Search, X } from 'lucide-react';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle, ErrorMessage, Input, Popover, PopoverContent, PopoverTrigger, Tooltip } from '@/shared/ui';
import { api, errorText, post, type Actor } from '@/shared/api/client';
import { UserMenu } from './UserMenu';
import { HOME_HREF, commitStudioLocation, studioHref, studioPages, activeStudioNavigation, type StudioLocation, type StudioPageId } from '@/router';
import type { AgentApplicationList } from '@agent-studio/contracts/legacy/agent/applications';
import type { StudioContexts, StudioContext } from '@/features/studio/contracts';

export function useNarrowViewport() {
  const [narrow,setNarrow]=useState(()=>typeof matchMedia!=='undefined'&&matchMedia('(max-width: 820px)').matches);
  useEffect(()=>{const query=matchMedia('(max-width: 820px)');const update=()=>setNarrow(query.matches);query.addEventListener('change',update);return()=>query.removeEventListener('change',update);},[]);
  return narrow;
}

export function ContextSwitcher({actor}:{actor:Actor}) {
  const client=useQueryClient();
  const [spaceSearch,setSpaceSearch]=useState('');
  const [open,setOpen]=useState(false),[pending,setPending]=useState<StudioContext|null>(null),[busy,setBusy]=useState(false),[error,setError]=useState('');
  // Settings caches only permissions. The switcher needs the full workspace list.
  const contexts=useQuery({
    queryKey:['studio-contexts',actor.userId,actor.workspaceId,'switcher'],
    enabled:open,
    queryFn:({signal})=>api<StudioContexts>('/me/contexts',{signal}),
  });
  const spaces=Array.isArray(contexts.data?.items) ? contexts.data.items : [];
  const current=spaces.find(item=>item.workspaceId===actor.workspaceId);
  return <><Popover open={open} onOpenChange={setOpen}><PopoverTrigger asChild><button type="button" className="studio-context-trigger" aria-label={`切换工作空间，当前${current?.workspaceName??actor.workspaceName}`}><span><strong>{current?.workspaceName??actor.workspaceName}</strong><small>{current?.tenantName??'当前工作空间'}</small></span><ChevronDown/></button></PopoverTrigger><PopoverContent align="end" className="studio-context-menu"><strong>租户 / 项目空间</strong><Input aria-label="搜索可切换空间" placeholder="搜索空间…" value={spaceSearch} onChange={event=>setSpaceSearch(event.target.value)}/>{contexts.isPending&&<p role="status">正在读取空间…</p>}<ErrorMessage message={contexts.error?errorText(contexts.error):''}/>{contexts.isError&&<Button onClick={()=>void contexts.refetch()}>重新加载</Button>}{spaces.filter(item=>`${item.workspaceName} ${item.tenantName??''}`.toLowerCase().includes(spaceSearch.toLowerCase())).map(item=><button type="button" key={item.workspaceId} aria-current={item.workspaceId===actor.workspaceId?'true':undefined} onClick={()=>{if(item.workspaceId===actor.workspaceId){setOpen(false);return;}setOpen(false);setPending(item);setError('');}}><span><strong>{item.workspaceName}</strong><small>{item.tenantName??'归属待确认'}{item.isDefaultWorkspace?' · 默认空间':''}{item.workspaceRole==='admin'?' · 管理员':''}</small></span>{item.workspaceId===actor.workspaceId&&<Check/>}</button>)}<Button onClick={()=>{setOpen(false);commitStudioLocation(studioHref('P23'));}}>管理项目空间</Button></PopoverContent></Popover>
    <Dialog open={Boolean(pending)} onOpenChange={value=>{if(!value&&!busy)setPending(null);}}><DialogContent className="studio-confirm-dialog"><DialogTitle>切换到 {pending?.workspaceName}？</DialogTitle><DialogDescription>当前页面将重新载入，未保存的输入不会带入新空间。正在运行的任务不会被取消，可返回原空间继续查看。</DialogDescription><ErrorMessage message={error}/><div className="dialog-actions"><Button disabled={busy} onClick={()=>setPending(null)}>取消</Button><Button variant="default" disabled={busy} onClick={async()=>{if(!pending)return;setBusy(true);setError('');try{await post('/me/context',{workspaceId:pending.workspaceId});await client.cancelQueries();
      // 先卸载旧账户/空间的工作台与 SSE，再清空缓存。已确认的切换不能被旧草稿的 beforeunload 留在原私有页面。
      flushSync(()=>window.dispatchEvent(new Event('studio:session-expired')));client.clear();history.replaceState(null,'',HOME_HREF);window.location.reload();
    }catch(cause){setError(errorText(cause));setBusy(false);}}}>{busy?'正在切换…':'确认切换'}</Button></div></DialogContent></Dialog>
  </>;
}

export function StudioHeader({actor,page,routeLocation,sidebarOpen,toggleSidebar,logout,onNavigate,onHref}:{actor:Actor;page:StudioPageId;routeLocation?:StudioLocation;sidebarOpen:boolean;toggleSidebar:()=>void;logout:()=>void;onNavigate:(page:StudioPageId)=>void;onHref:(href:string)=>void}) {
  const [searchOpen,setSearchOpen]=useState(false),[search,setSearch]=useState('');
  const searchTrigger=useRef<HTMLButtonElement>(null);
  const parent=studioPages.find(item=>item.id===(routeLocation?.navigationPage??activeStudioNavigation(page)))!;
  // The playground shows its active modality in the toolbar just below the breadcrumb.
  const current=page==='P03'?parent:routeLocation??studioPages.find(item=>item.id===page)!;
  const applications=useQuery({queryKey:['studio-search-applications',actor.userId,actor.workspaceId,search],queryFn:({signal})=>api<AgentApplicationList>(`/agent-applications?limit=20&search=${encodeURIComponent(search)}`,{signal}),enabled:searchOpen});
  useEffect(()=>{const key=(event:KeyboardEvent)=>{if((event.metaKey||event.ctrlKey)&&event.key.toLowerCase()==='k'){event.preventDefault();setSearchOpen(value=>!value);}};window.addEventListener('keydown',key);return()=>window.removeEventListener('keydown',key);},[]);
  const found=studioPages.filter(item=>item.navigation&&`${item.label} ${item.group}`.toLowerCase().includes(search.toLowerCase()));
  return <><header className="studio-topbar" data-testid="studio-topbar"><Tooltip content={sidebarOpen?'收起侧边栏':'打开侧边栏'}><Button variant="ghost" size="icon" aria-label={sidebarOpen?'收起侧边栏':'打开侧边栏'} onClick={toggleSidebar}>{sidebarOpen?<PanelLeftClose/>:<PanelLeftOpen/>}</Button></Tooltip><div className="studio-breadcrumb"><span>{current.group}</span><span aria-hidden="true">/</span>{parent.label!==current.label&&<><a href={parent.href} title={`返回${parent.label}`} onClick={event=>{event.preventDefault();onNavigate(parent.id);}}>{parent.label}</a><span aria-hidden="true">/</span></>}<strong key={current.label} aria-current="page">{current.label}</strong></div><button ref={searchTrigger} type="button" className="studio-global-search" onClick={()=>setSearchOpen(true)} aria-label="搜索 Agent、页面、资源"><Search/><span>搜索 Agent、页面、资源…</span><kbd>⌘K</kbd></button><div className="studio-header-spacer"/><ContextSwitcher actor={actor}/><UserMenu actor={actor} logout={logout}/></header>
    <Dialog open={searchOpen} onOpenChange={setSearchOpen}><DialogContent className="studio-search-dialog" onCloseAutoFocus={event=>{event.preventDefault();searchTrigger.current?.focus();}}><header><DialogTitle>搜索工作台</DialogTitle><Tooltip content="关闭搜索"><Button variant="ghost" size="icon" aria-label="关闭搜索" onClick={()=>setSearchOpen(false)}><X/></Button></Tooltip></header><DialogDescription className="sr-only">查找工作台页面和当前账户可访问的应用</DialogDescription><Input aria-label="搜索 Agent、页面、资源" value={search} onChange={event=>setSearch(event.target.value)} placeholder="输入页面或应用名称" autoFocus/><div className="studio-search-results"><h3>页面</h3>{found.map(item=><button type="button" key={item.id} onClick={()=>{setSearchOpen(false);onNavigate(item.id);}}><span>{item.label}</span><small>{item.group}</small></button>)}{!found.length&&<p>没有找到匹配页面</p>}<h3>我的应用</h3>{applications.isPending&&<p role="status">正在搜索…</p>}<ErrorMessage message={applications.error?errorText(applications.error):''}/>{applications.isError&&<Button onClick={()=>void applications.refetch()}>重新加载</Button>}{applications.data?.items.map(item=><button type="button" key={item.id} onClick={()=>{setSearchOpen(false);onHref(`/agents/overview?application=${encodeURIComponent(item.id)}`);}}><NameText name={item.name}/><small>{item.status==='published'?'已发布':'等待发布'}</small></button>)}{applications.isSuccess&&!applications.data.items.length&&<p>没有找到符合条件的应用</p>}</div></DialogContent></Dialog>
  </>;
}
