import { useEffect, useState } from 'react';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle } from '../../../../../packages/ui';

/** 路由离开和刷新均保留未保存确认；不取消任何后台运行。 */
export function useNavigationGuard(dirty:boolean) {
  const [pending,setPending]=useState<(()=>void)|null>(null);
  useEffect(()=>{
    if(!dirty)return;
    const beforeNavigate=(event:Event)=>{const navigation=event as CustomEvent<{proceed:()=>void}>;event.preventDefault();setPending(()=>navigation.detail.proceed);};
    const beforeUnload=(event:BeforeUnloadEvent)=>event.preventDefault();
    window.addEventListener('studio:before-navigate',beforeNavigate);window.addEventListener('beforeunload',beforeUnload);
    return()=>{window.removeEventListener('studio:before-navigate',beforeNavigate);window.removeEventListener('beforeunload',beforeUnload);};
  },[dirty]);
  return <Dialog open={Boolean(pending)} onOpenChange={open=>{if(!open)setPending(null);}}><DialogContent className="studio-confirm-dialog"><DialogTitle>放弃未保存的修改？</DialogTitle><DialogDescription>离开后仅丢弃当前编辑内容；已经保存的草稿、发布版本和历史记录不受影响。</DialogDescription><div className="dialog-actions"><Button onClick={()=>setPending(null)}>继续编辑</Button><Button variant="default" onClick={()=>{const proceed=pending;setPending(null);proceed?.();}}>放弃修改并离开</Button></div></DialogContent></Dialog>;
}
