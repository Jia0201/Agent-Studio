import { forwardRef, type ReactNode } from 'react';
import { History, Plus, SlidersHorizontal } from 'lucide-react';
import { Button } from '../workbench-ui/index';

import { WorkbenchTopbar } from './WorkbenchTopbar';

export const ChatTopbar=forwardRef<HTMLButtonElement,{modalities?:ReactNode;dual:boolean;running:boolean;sidebarOpen:boolean;debugOpen:boolean;environment:string;role:string;mockEnabled:boolean;toggleMode:(dual:boolean)=>void;openSidebar:()=>void;toggleAssets:()=>void;toggleDebug:()=>void;newConversation:()=>void}>(({modalities,dual,running,sidebarOpen,debugOpen,environment,mockEnabled,toggleMode,openSidebar,toggleAssets,toggleDebug,newConversation},ref)=>
  <WorkbenchTopbar sidebarOpen={sidebarOpen} openSidebar={openSidebar} environment={environment} mockEnabled={mockEnabled} testId="chat-topbar" modes={<>{modalities}<div className="segment" aria-label="运行模式"><button className={!dual?'active':''} aria-pressed={!dual} disabled={running} onClick={()=>toggleMode(false)}>单模型</button><button className={dual?'active':''} aria-pressed={dual} disabled={running} onClick={()=>toggleMode(true)}>双模型</button></div></>}>
    <Button variant="ghost" onClick={toggleAssets}><History/>会话资产</Button>
    <Button ref={ref} aria-controls="debug-panel" aria-expanded={debugOpen} onClick={toggleDebug}><SlidersHorizontal/>调试</Button>
    <Button onClick={newConversation}><Plus/>新对话</Button>
  </WorkbenchTopbar>);
ChatTopbar.displayName='ChatTopbar';
