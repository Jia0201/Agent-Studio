import { Activity, BookOpen, Bot, Brain, Boxes, FileCode2, FlaskConical, Grid2X2, Home, LayoutTemplate, MessageSquare, Network, PanelLeftClose, Plug, Settings, Smartphone, TextQuote, Users, Wrench } from 'lucide-react';
import type { ReactNode } from 'react';
import { Button, Tooltip } from '@/shared/ui';
import { NameText } from '@/shared/ui/NameText';
import { HOME_HREF, studioHref, activeStudioNavigation, studioPages, type StudioPageId } from '@/router';

const icons = { tools:Wrench, prompts:TextQuote, evaluations:FlaskConical, P00:Home,P01:Bot,P03:MessageSquare,P17:Smartphone,P04:Network,P18:LayoutTemplate,P25:Grid2X2,P13:FileCode2,P15:Plug,P19:Boxes,P10:Brain,P22:BookOpen,P20:Activity,P23:Users,P28:Settings };

// 形状来自 20260927 交接包 prototype-brand-mark.svg；不是重新设计品牌。
export function StudioBrandMark() {
  return <svg aria-hidden="true" className="studio-brand-mark" viewBox="0 0 28 28"><g fill="currentColor" stroke="none"><rect height="7" rx="3.5" transform="rotate(42 9 6.5)" width="12" x="3" y="3"/><rect height="12" rx="3.5" transform="rotate(42 20.5 9)" width="7" x="17" y="3"/><rect height="7" rx="3.5" transform="rotate(42 19 21.5)" width="12" x="13" y="18"/><rect height="12" rx="3.5" transform="rotate(42 7.5 19)" width="7" x="4" y="13"/></g></svg>;
}

export function AgentSidebar({ page, onNavigate, onDirectoryIntent, close, expanded, userMenu, applicationName, applicationHref, onCurrentApplication }: {
  page:StudioPageId;onNavigate:(page:StudioPageId)=>void;onDirectoryIntent?:(page:StudioPageId)=>void;close:()=>void;expanded:boolean;userMenu?:ReactNode;
  applicationName?:string|null;applicationHref?:string;onCurrentApplication?:()=>void;
}) {
  const active=activeStudioNavigation(page);
  return <aside className="studio-sidebar" aria-label="主导航">
    <div className="studio-sidebar-brand"><a href={HOME_HREF} aria-label="AgentStudio 首页" onClick={event=>{event.preventDefault();onNavigate('P00');}}><StudioBrandMark/><span>AgentStudio</span></a><Tooltip content="关闭侧边栏"><Button variant="ghost" size="icon" className="studio-sidebar-close" aria-label="关闭侧边栏" onClick={close}><PanelLeftClose/></Button></Tooltip></div>
    <nav className="studio-nav" aria-label="工作台页面">
      {['工作台','体验','建设','资源','观测与管理'].map(group=><div className="studio-nav-group" key={group}>{group!=='工作台'&&<div className="studio-nav-group-title">{group}</div>}{studioPages.filter(item=>item.navigation&&item.group===group).map(item=>{
        const Icon=icons[item.id as keyof typeof icons]??Bot;
        const link=<a key={item.id} href={item.href} onPointerEnter={()=>onDirectoryIntent?.(item.id)} onFocus={()=>onDirectoryIntent?.(item.id)} aria-label={item.label} aria-current={active===item.id?'page':undefined} onClick={event=>{event.preventDefault();onNavigate(item.id);}}><Icon aria-hidden="true"/><span>{item.label}</span></a>;
        return expanded?link:<Tooltip key={item.id} content={item.label}>{link}</Tooltip>;
      })}</div>)}
      {applicationName&&onCurrentApplication&&<div className="studio-current-application"><span>当前应用</span><a href={applicationHref??studioHref('P05')} onClick={event=>{if(event.metaKey||event.ctrlKey||event.shiftKey||event.altKey)return;event.preventDefault();onCurrentApplication();}} aria-label={applicationName}><Network/><NameText name={applicationName}/></a></div>}
    </nav>
    {userMenu&&<div className="studio-sidebar-footer">{userMenu}</div>}
  </aside>;
}
