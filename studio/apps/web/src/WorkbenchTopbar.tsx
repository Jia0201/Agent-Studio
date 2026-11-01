import type { ReactNode } from 'react';
import { PanelLeftOpen } from 'lucide-react';
import { Button, Tooltip } from '../../../packages/ui/index';

export type WorkbenchTopbarProps={sidebarOpen:boolean;openSidebar:()=>void;modes?:ReactNode;children?:ReactNode;environment?:string;mockEnabled?:boolean;testId?:string};
export function WorkbenchTopbar({sidebarOpen,openSidebar,modes,children,environment,mockEnabled,testId='workbench-topbar'}:WorkbenchTopbarProps) {
  return <header className="chat-topbar" data-testid={testId}>
    {!sidebarOpen&&<Tooltip content="打开侧边栏"><Button variant="ghost" size="icon" aria-label="展开侧边栏" onClick={openSidebar}><PanelLeftOpen/></Button></Tooltip>}
    <div className="topbar-primary">{modes}</div><span className="spacer"/>
    <div className="topbar-actions">
    {mockEnabled&&<span className="badge environment-note">本地 Mock</span>}<span className="chat-environment">{environment}</span>
    {children}</div>
  </header>;
}
