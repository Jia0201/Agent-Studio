import {SubmissionFeedback} from '../../SubmissionFeedback';
import { AgentAvatar } from './AgentIconPicker';
import { Monitor, Send, Smartphone, Square, MessageSquarePlus, RefreshCw } from 'lucide-react';
import { Tooltip } from '../../../workbench-ui';
import { useEffect, useRef, type FormEvent, type KeyboardEvent } from 'react';
import { MarkdownMessage } from '../../MarkdownMessage';
import type { AgentMessageView, AgentRunView, DataState } from './types';
import { AgentDataState, AgentSkeleton, AgentStatusBadge } from './AgentState';

export function AgentConversationWorkspace({ hideModeSwitch=false, state, messages, run, sessionId, mode, draft, disabled, submitting, cancelPending, disabledReason, connectionNotice, error, onModeChange, onDraftChange, onSend, onCancel, onRefresh, onNewSession, onReconcile }: {
  hideModeSwitch?:boolean; state: DataState; messages: AgentMessageView[]; run?: AgentRunView | null; sessionId: string; mode: 'web' | 'mobile'; draft: string;
  disabled?: boolean; submitting?:boolean; cancelPending?:boolean; disabledReason?:string; connectionNotice?:string; error?:string;
  onModeChange: (mode: 'web' | 'mobile') => void; onDraftChange: (value: string) => void; onSend: () => void; onCancel?: () => void; onRefresh?:()=>void; onNewSession?:()=>void; onReconcile?:()=>void;
}) {
  const active = run && !['succeeded', 'failed', 'cancelled', 'timed_out', 'unknown'].includes(run.status);
  const blocked=disabled||submitting||Boolean(active)||Boolean(onReconcile);
  const viewport=useRef<HTMLElement>(null),textarea=useRef<HTMLTextAreaElement>(null),follow=useRef(true);
  useEffect(()=>{const node=textarea.current;if(node){node.style.height='auto';node.style.height=`${Math.min(144,node.scrollHeight)}px`;}},[draft]);
  useEffect(()=>{const node=viewport.current;if(node&&follow.current&&node.scrollHeight>node.clientHeight)node.scrollTop=node.scrollHeight;},[messages]);
  const submit = (event: FormEvent) => { event.preventDefault(); if (draft.trim() && !blocked) onSend(); };
  const keyDown = (event: KeyboardEvent<HTMLTextAreaElement>) => { if (event.key === 'Enter' && !event.shiftKey && !event.nativeEvent.isComposing&&event.nativeEvent.keyCode!==229) { event.preventDefault(); if (draft.trim() && !blocked) onSend(); } };
  return <div className="as-conversation" data-run-id={run?.id} data-session-id={sessionId}>
    <div className="as-conversation__toolbar">
      {!hideModeSwitch&&<div className="as-segment" role="group" aria-label="对话视图"><button type="button" className={mode === 'web' ? 'is-active' : ''} onClick={() => onModeChange('web')}><Monitor aria-hidden="true"/>网页</button><button type="button" className={mode === 'mobile' ? 'is-active' : ''} onClick={() => onModeChange('mobile')}><Smartphone aria-hidden="true"/>手机预览</button></div>}
      <span>Session <code>{sessionId}</code></span>{run&&<AgentStatusBadge status={run.status}/>}
      {onRefresh&&<Tooltip content="刷新运行状态"><button className="as-icon-button" type="button" aria-label="刷新运行状态" onClick={onRefresh}><RefreshCw/></button></Tooltip>}
      {onNewSession&&<Tooltip content="新会话"><button className="as-icon-button" type="button" aria-label="新会话" disabled={submitting} onClick={onNewSession}><MessageSquarePlus/></button></Tooltip>}
    </div>
    <div className={`as-conversation__stage as-conversation__stage--${mode}`}>
      <section className="as-messages" aria-label="对话消息" ref={viewport} onScroll={()=>{const node=viewport.current;if(node)follow.current=node.scrollHeight-node.clientHeight-node.scrollTop<80;}}>
        {state==='loading'&&<AgentSkeleton rows={3}/>}
        {state==='error'&&<AgentDataState state="error" title="会话读取失败" description={error||'未能读取持久运行状态。'} action={onRefresh?{label:'重新读取',onClick:onRefresh}:undefined}/>}
        {!run&&messages.length===0&&(state==='empty'||state==='ready')&&<AgentDataState state="empty" title="开始调试当前应用" description="使用已保存配置进行网页调试，不生成正式发布版本。"/>}
        {messages.map(message=><article key={message.id} className={`as-message as-message--${message.role}`} data-sequence={message.sequence}><span title={message.memberLabel}>{message.role==='assistant'?<span className="as-message-avatar"><AgentAvatar icon={message.icon}/></span>:message.role==='user'?'你':message.role}</span><div>{message.role==='assistant'?<><small className="as-message-member-name">{message.memberLabel??'Agent'}</small><MarkdownMessage text={message.content}/></>:<>{message.content}{message.deliveryState&&<SubmissionFeedback phase={message.deliveryState} error={message.deliveryMessage}/>}</>}</div></article>)}
        {active&&<div className="as-run-progress" role="status"><AgentStatusBadge status={run.status}/><span>{run.status==='cancel_requested'?'正在等待执行器确认取消；已发生的操作不会撤销。':run.status==='queued'?'任务已进入队列。':run.status==='dispatching'?'正在连接 AgentScope 执行器。':'正在等待执行器的持久事件与结果。'}</span></div>}
        {run&&(run.error||run.errorCode||run.status==='unknown')&&<div className="as-run-error" role="alert"><strong>{run.status==='unknown'?'执行结果未知，请先核对运行记录':run.error?.code||run.errorCode||'运行未完成'}</strong><p>{run.error?.safeMessage||run.safeMessage||'不能确认上游执行结果，系统不会自动重新提交。'}</p><code>Run {run.id}</code>{run.error?.stage&&<small>阶段：{run.error.stage}</small>}</div>}
        {active&&connectionNotice&&<p className="as-inline-note" role="status">{connectionNotice}</p>}
      </section>
      <div className="as-composer-area">{cancelPending&&<p className="as-composer-notice" role="status">正在提交取消请求，等待执行服务确认…</p>}{disabledReason&&<p className="as-composer-notice">{disabledReason}</p>}{error&&state!=='error'&&<p className="as-composer-notice as-error" role="alert">{error}</p>}{onReconcile&&<div className="as-composer-notice"><button type="button" className="as-button" disabled={submitting} onClick={onReconcile}>核对本次提交</button><span>只读取运行记录，不重新派发。</span></div>}<form className="as-agent-composer" onSubmit={submit}>
        <textarea ref={textarea} value={draft} rows={1} placeholder="给 Agent 发送消息" aria-label="给 Agent 发送消息" onKeyDown={keyDown} onChange={event=>onDraftChange(event.target.value)}/>
        {active&&onCancel?<button type="button" aria-label="请求取消运行" aria-busy={cancelPending} disabled={cancelPending||run.status==='cancel_requested'} onClick={onCancel}><Square aria-hidden="true"/></button>:<button type="submit" aria-label="发送消息" disabled={blocked||!draft.trim()}><Send aria-hidden="true"/></button>}
      </form></div>
    </div>
  </div>;
}
