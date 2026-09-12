import { AudioLines, Bot, ChartNoAxesColumn, History, Image, MessageSquare, PanelLeftClose, Settings2, TextQuote, Sparkles, Video, Waypoints } from 'lucide-react';
import { Button, Tooltip } from '../../../packages/ui/index';
import type { ReactNode } from 'react';
import type { Route } from './routes';

const icons:Record<Route,typeof MessageSquare>={chat:MessageSquare,prompts:TextQuote,text:Sparkles,image:Image,audio:AudioLines,video:Video,vector:Waypoints,models:Settings2,history:History,usage:ChartNoAxesColumn,agent:Bot};

export function Sidebar({ route, routes, navigate, close, userMenu }: { route:Route; routes:{id:Route;label:string}[]; navigate:(route:Route)=>void; close:()=>void; userMenu:ReactNode }) {
  return <aside className="sidebar" aria-label="主导航">
    <div className="sidebar-brand-row"><a className="brand" href="#chat" onClick={()=>navigate('chat')}>AI Studio <span>V1</span></a><Tooltip content="关闭侧边栏"><Button variant="ghost" size="icon" className="sidebar-close" aria-label="关闭侧边栏" onClick={close}><PanelLeftClose/></Button></Tooltip></div>
    <nav>{routes.map(item=>{const Icon=icons[item.id];return <a key={item.id} href={`#${item.id}`} aria-current={route===item.id?'page':undefined} onClick={()=>navigate(item.id)}><Icon/><span>{item.label}</span>{item.id==='agent'&&<span className="badge">预览</span>}</a>;})}</nav>
    <div className="sidebar-footer">{userMenu}</div>
  </aside>;
}
