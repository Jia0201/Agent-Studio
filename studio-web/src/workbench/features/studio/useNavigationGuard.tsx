import { useEffect, useState } from 'react';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle } from '../../../workbench-ui';

/** 路由离开和刷新均保留未保存确认；不取消任何后台运行。 */
type LeaveCopy={title?:string;description?:string;stayLabel?:string;leaveLabel?:string};
function useLeaveConfirmation(dirty:boolean,copy:LeaveCopy={}) {
  const [pending,setPending]=useState<(()=>void)|null>(null);
  useEffect(()=>{
    if(!dirty)return;
    const beforeNavigate=(event:Event)=>{const navigation=event as CustomEvent<{proceed:()=>void}>;event.preventDefault();setPending(()=>navigation.detail.proceed);};
    const beforeUnload=(event:BeforeUnloadEvent)=>event.preventDefault();
    window.addEventListener('studio:before-navigate',beforeNavigate);window.addEventListener('beforeunload',beforeUnload);
    return()=>{window.removeEventListener('studio:before-navigate',beforeNavigate);window.removeEventListener('beforeunload',beforeUnload);};
  },[dirty]);
  const requestLeave=(proceed:()=>void)=>{if(dirty)setPending(()=>proceed);else proceed();};
  const guard=<Dialog open={Boolean(pending)} onOpenChange={open=>{if(!open)setPending(null);}}><DialogContent className="studio-confirm-dialog"><DialogTitle>{copy.title??'放弃未保存的修改？'}</DialogTitle><DialogDescription>{copy.description??'离开后仅丢弃当前编辑内容；已经保存的草稿、发布版本和历史记录不受影响。'}</DialogDescription><div className="dialog-actions"><Button onClick={()=>setPending(null)}>{copy.stayLabel??'继续编辑'}</Button><Button variant="default" onClick={()=>{const proceed=pending;setPending(null);proceed?.();}}>{copy.leaveLabel??'放弃修改并离开'}</Button></div></DialogContent></Dialog>;
  return {requestLeave,guard};
}
export function useNavigationGuard(dirty:boolean,copy?:LeaveCopy){return useLeaveConfirmation(dirty,copy).guard;}
/** 弹窗关闭和全局导航使用同一份未保存确认。 */
export function useEditorGuard(dirty:boolean){return useLeaveConfirmation(dirty);}
