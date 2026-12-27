import { ChevronDown, Activity, BookOpen, Bot, Brain, Boxes, FileCode2, FlaskConical, Grid2X2, Home, LayoutTemplate, MessageSquare, Network, PanelLeftClose, Plug, Settings, Smartphone, TextQuote, Users, Wrench } from 'lucide-react';
import { useEffect, useState, type ReactNode } from 'react';
import { Button, Tooltip } from '@/shared/ui';
import { HOME_HREF, activeStudioNavigation, studioPages, type StudioPageId } from '@/router';

const icons = { tools:Wrench, prompts:TextQuote, evaluations:FlaskConical, P00:Home,P01:Bot,P03:MessageSquare,P17:Smartphone,P04:Network,P18:LayoutTemplate,P25:Grid2X2,P13:FileCode2,P15:Plug,P19:Boxes,P10:Brain,P22:BookOpen,P20:Activity,P23:Users,P28:Settings };
const groupEntryLabels: Partial<Record<StudioPageId, string>> = {
  P13: 'Skills 列表', P22: '知识库', P20: '链路观测', evaluations: '评测',
};

// 形状来自 20260927 交接包 prototype-brand-mark.svg；不是重新设计品牌。
export function StudioBrandMark() {
  return <svg aria-hidden="true" className="studio-brand-mark" viewBox="0 0 28 28"><g fill="currentColor" stroke="none"><rect height="7" rx="3.5" transform="rotate(42 9 6.5)" width="12" x="3" y="3"/><rect height="12" rx="3.5" transform="rotate(42 20.5 9)" width="7" x="17" y="3"/><rect height="7" rx="3.5" transform="rotate(42 19 21.5)" width="12" x="13" y="18"/><rect height="12" rx="3.5" transform="rotate(42 7.5 19)" width="7" x="4" y="13"/></g></svg>;
}

export function AgentSidebar({ page, onNavigate, onDirectoryIntent, close, expand, expanded, userMenu }: {
  page:StudioPageId;onNavigate:(page:StudioPageId)=>void;onDirectoryIntent?:(page:StudioPageId)=>void;close:()=>void;expand?:()=>void;expanded:boolean;userMenu?:ReactNode;
}) {
  const active=activeStudioNavigation(page);
  const [openedGroups, setOpenedGroups] = useState<Record<string,boolean>>({[active]:true});
  useEffect(() => {
    if (groupEntryLabels[active]) setOpenedGroups(groups => ({...groups,[active]:true}));
  },[active,page]);
  return <aside className="studio-sidebar" aria-label="主导航">
    <div className="studio-sidebar-brand"><a href={HOME_HREF} aria-label="AgentStudio 首页" onClick={event=>{event.preventDefault();onNavigate('P00');}}><StudioBrandMark/><span>AgentStudio</span></a><Tooltip content="关闭侧边栏"><Button variant="ghost" size="icon" className="studio-sidebar-close" aria-label="关闭侧边栏" onClick={close}><PanelLeftClose/></Button></Tooltip></div>
    <nav className="studio-nav" aria-label="工作台页面">
      {['工作台','体验','建设','资源','观测与管理'].map(group=><div className="studio-nav-group" key={group}>{group!=='工作台'&&<div className="studio-nav-group-title">{group}</div>}{studioPages.filter(item=>item.navigation&&item.group===group).map(item=>{
        const Icon=icons[item.id as keyof typeof icons]??Bot;
        const entryLabel=groupEntryLabels[item.id];
        if (entryLabel) {
          const children=studioPages.filter(child=>child.parent===item.id &&
            (item.id!=='P13' || child.id==='skill-builder'));
          const opened=expanded && !!openedGroups[item.id];
          const toggle=<button className="studio-kb-toggle" type="button" aria-label={item.label}
            aria-expanded={opened} data-active={active===item.id} onClick={()=>{
              if (!expanded) expand?.();
              setOpenedGroups(groups=>({...groups,[item.id]:!opened}));
            }}><Icon aria-hidden="true"/>{expanded && <><span>{item.label}</span><ChevronDown aria-hidden="true"/></>}</button>;
          return <div className="studio-kb-menu" key={item.id}>
            {expanded ? toggle : <Tooltip content={item.label}>{toggle}</Tooltip>}
            {opened && <div className="studio-kb-links">
              {[item,...children].map(child=>
                <a key={child.id} href={child.href} aria-current={page===child.id?'page':undefined}
                  onPointerEnter={()=>onDirectoryIntent?.(child.id)} onFocus={()=>onDirectoryIntent?.(child.id)}
                  onClick={event=>{if(!event.metaKey&&!event.ctrlKey){event.preventDefault();onNavigate(child.id);}}}>
                  {child.id===item.id ? entryLabel : child.id==='skill-builder' ? '智能创建' : child.label}
                </a>)}
            </div>}
          </div>;
        }
        const link=<a key={item.id} href={item.href} onPointerEnter={()=>onDirectoryIntent?.(item.id)} onFocus={()=>onDirectoryIntent?.(item.id)} aria-label={item.label} aria-current={active===item.id?'page':undefined} onClick={event=>{event.preventDefault();onNavigate(item.id);}}><Icon aria-hidden="true"/><span>{item.label}</span></a>;
        return expanded?link:<Tooltip key={item.id} content={item.label}>{link}</Tooltip>;
      })}</div>)}
    </nav>
    {userMenu&&<div className="studio-sidebar-footer">{userMenu}</div>}
  </aside>;
}
