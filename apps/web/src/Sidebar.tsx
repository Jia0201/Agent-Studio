import { AudioLines, Bot, ChartNoAxesColumn, ChevronDown, FlaskConical, History, Image, MessageSquare, PanelLeftClose, Settings2, TextQuote, Sparkles, Video, Waypoints } from 'lucide-react';
import { Button, Tooltip } from '../../../packages/ui/index';
import { useState, type ReactNode } from 'react';
import type { Route } from './routes';

const icons:Record<Route,typeof MessageSquare>={chat:MessageSquare,prompts:TextQuote,text:Sparkles,image:Image,audio:AudioLines,video:Video,vector:Waypoints,models:Settings2,history:History,usage:ChartNoAxesColumn,agent:Bot};
const experimentRoutes = new Set<Route>(['chat','text','image','audio','video']);

export function Sidebar({ route, routes, navigate, close, open, expanded, userMenu }: { route:Route; routes:{id:Route;label:string}[]; navigate:(route:Route)=>void; close:()=>void; open:()=>void; expanded:boolean; userMenu:ReactNode }) {
  const [experimentsOpen,setExperimentsOpen]=useState(false);
  const experimentItems=routes.filter(item=>experimentRoutes.has(item.id));
  const otherItems=routes.filter(item=>!experimentRoutes.has(item.id));
  const link=(item:{id:Route;label:string})=>{const Icon=icons[item.id];return <a key={item.id} href={`#${item.id}`} aria-current={route===item.id?'page':undefined} onClick={()=>navigate(item.id)}><Icon/><span>{item.label}</span>{item.id==='agent'&&<span className="badge">预览</span>}</a>;};
  return <aside className="sidebar" aria-label="主导航">
    <div className="sidebar-brand-row"><a className="brand" href="#chat" onClick={()=>navigate('chat')}>AI Studio <span>V1</span></a><Tooltip content="关闭侧边栏"><Button variant="ghost" size="icon" className="sidebar-close" aria-label="关闭侧边栏" onClick={close}><PanelLeftClose/></Button></Tooltip></div>
    <nav>{experimentItems.length>0&&<div className="sidebar-group"><button type="button" className={`sidebar-group-toggle ${experimentRoutes.has(route)?'active':''}`} aria-label="模型实验" aria-expanded={experimentsOpen} aria-controls="sidebar-experiment-links" onClick={()=>{if(!expanded){open();setExperimentsOpen(true);}else setExperimentsOpen(value=>!value);}}><FlaskConical/><span>模型实验</span><ChevronDown className={`sidebar-group-chevron ${experimentsOpen?'open':''}`}/></button><div id="sidebar-experiment-links" className="sidebar-group-links" hidden={!experimentsOpen}>{experimentItems.map(link)}</div></div>}{otherItems.map(link)}</nav>
    <div className="sidebar-footer">{userMenu}</div>
  </aside>;
}
