import {useEffect,useRef,useState,type FormEvent} from 'react';
import {RunReply} from '@/components/ResultCards';
import {ReloadButton} from '@/components/ReloadButton';
import {connectionExpired, serviceUnavailable} from '@/lib/feedback';
import type {SessionFileInput} from '@agent-studio/contracts/legacy/agent/sandbox';
import {ChannelDownloads,ChannelFileNotice,ChannelFilePicker,useChannelFiles} from '@/components/SessionFiles';
import {entryPolicy,notifyHost,trustedCommand,type HostConnection} from '@/lib/host-control';
import {allowedParentOrigins,isTrustedBootstrap,parentOriginForUrl,PROTOCOL_VERSION} from '@/lib/protocol';
import {ChannelClient,ChannelError,authorizationLost,activeRun,mergeEvents,message,replyText,submissionUnknown,type AgentEvent,type AgentRunView,type MobilePresentation,type MobileSessionSummary} from '@/lib/channel';
const parentOrigins=allowedParentOrigins(import.meta.env.VITE_STUDIO_PARENT_ORIGINS??'http://127.0.0.1:5180');
const statusLabels:Record<string,string>={queued:'等待执行',dispatching:'正在接收',running:'正在回复',waiting_input:'等待输入',waiting_tool_confirmation:'等待操作确认',cancel_requested:'正在停止',succeeded:'已完成',failed:serviceUnavailable,cancelled:'已停止',timed_out:'执行超时',unknown:'结果未知'};
export function App(){const [epoch,setEpoch]=useState(0);return <ConnectionGate key={epoch} retrying={epoch>0} reconnect={()=>setEpoch(v=>v+1)}/>;}
function ConnectionGate({reconnect,retrying}:{reconnect:()=>void;retrying:boolean}){
  const [connection,setConnection]=useState<{client:ChannelClient;presentation:MobilePresentation;expiresAt:string;hostConnection?:HostConnection}|null>(null),[error,setError]=useState(''),[exchanging,setExchanging]=useState(false);
  useEffect(()=>{
    const path=window.location.pathname,external=/^\/e\/([0-9a-f-]{36})\/?$/i.exec(path),preview=/^\/preview\/([0-9a-f-]{36})\/?$/i.exec(path);
    const client=new ChannelClient(undefined,external||preview?'experience':'preview-legacy');let closed=false,consumed=false,listener:((event:MessageEvent)=>void)|undefined;
    const connect=async()=>{try{
      let allowed=parentOrigins;
      if(external){const policy=await entryPolicy(external[1]);if(closed)return;allowed=allowedParentOrigins(policy.embedOrigins.join(','));
        if(policy.accessMode==='public'){setExchanging(true);const result=await client.guest(external[1]);if(!closed)setConnection({client,...result});return;}}
      const origin=parentOriginForUrl(window.location.search,allowed),host=window.parent!==window?window.parent:window.opener;
      if(!origin||!host){setError(external?'此体验需要由接入方登录后授权。':'请从已授权的 Agent Studio 对话入口打开。');return;}
      const nonce=crypto.randomUUID(),hostConnection={host,origin,nonce};
      listener=async(event:MessageEvent)=>{if(consumed||!isTrustedBootstrap(event,host,origin,nonce))return;consumed=true;setExchanging(true);
        try{const result=await client.exchange(event.data.ticket,nonce);if(!closed){host.postMessage({type:'agent-studio.h5.connected',protocolVersion:PROTOCOL_VERSION,nonce},origin);setConnection({client,...result,hostConnection});}}
        catch(cause){if(!closed){host.postMessage({type:'agent-studio.h5.error',protocolVersion:PROTOCOL_VERSION,nonce,message:'对话连接失败，请重新授权。'},origin);setError(message(cause));}}finally{if(!closed)setExchanging(false);}};
      window.addEventListener('message',listener);host.postMessage({type:'agent-studio.h5.ready',protocolVersion:PROTOCOL_VERSION,nonce,...(external?{experienceId:external[1]}:preview?{experienceId:preview[1]}:{})},origin);
    }catch(cause){if(!closed)setError(message(cause));}finally{if(!closed)setExchanging(false);}};
    void connect();return()=>{closed=true;if(listener)window.removeEventListener('message',listener);client.clear();};
  },[]);
  return connection?<Chat {...connection} reconnect={reconnect}/>:<section className="connection">
    <span className="mark" aria-hidden="true">✦</span><h1>Agent Studio</h1>
    {error?<p role="alert">{error}</p>:<p role="status">{exchanging?'正在连接对话…':'正在等待安全连接…'}</p>}
    {(error||retrying)&&<ReloadButton onReload={reconnect} busy={!error}/>}
  </section>;
}
type Pending={key:string;body:SessionFileInput & {input:string;sessionId?:string}};
function Chat({client,presentation:initialPresentation,expiresAt,reconnect,hostConnection}:{client:ChannelClient;presentation:MobilePresentation;expiresAt:string;reconnect:()=>void;hostConnection?:HostConnection}){
  const [presentation,setPresentation]=useState(initialPresentation),[sessionId,setSessionId]=useState(''),[runs,setRuns]=useState<AgentRunView[]>([]),[events,setEvents]=useState<AgentEvent[]>([]),[input,setInput]=useState(''),[error,setError]=useState(''),[submitting,setSubmitting]=useState(false),[unknown,setUnknown]=useState(false),[expired,setExpired]=useState(false),[admission,setAdmission]=useState<string[]|null>(null),[history,setHistory]=useState<MobileSessionSummary[]>([]),[historyOpen,setHistoryOpen]=useState(false),[historyLoading,setHistoryLoading]=useState(false),[loading,setLoading]=useState(false),[cancelPending,setCancelPending]=useState(false);
  const pending=useRef<Pending|null>(null),posting=useRef(false),eventsRef=useRef(events),cursors=useRef(new Map<string,string>()),generation=useRef(0),bottom=useRef<HTMLDivElement>(null);eventsRef.current=events;
  const run=[...runs].reverse().find(activeRun)??runs.at(-1),working=activeRun(run),busy=working||admission!==null;
  const commandReceipts=useRef(new Map<string,Promise<{status:'ok'|'rejected';code?:string}>>()),navigating=useRef(false);
  useEffect(()=>{notifyHost(hostConnection,{type:'agent-studio.h5.session-changed',sessionId:sessionId||null});},[hostConnection,sessionId]);
  useEffect(()=>{if(sessionId)notifyHost(hostConnection,{type:'agent-studio.h5.run-changed',sessionId,runId:run?.id??null,status:run?.status});},[hostConnection,sessionId,run?.id,run?.status]);
  useEffect(()=>{if(expired)notifyHost(hostConnection,{type:'agent-studio.h5.authorization-expired',code:'CHANNEL_EXPIRED'});},[hostConnection,expired]);
  const fail=(cause:unknown)=>{setError(message(cause));if(cause instanceof ChannelError&&authorizationLost(cause.status,cause.code))setExpired(true);};
  useEffect(()=>{const timer=setTimeout(()=>{client.clear();setError(connectionExpired);setExpired(true);},Math.max(0,Date.parse(expiresAt)-Date.now()));return()=>clearTimeout(timer);},[client,expiresAt]);
  useEffect(()=>{bottom.current?.scrollIntoView({block:'end',behavior:'smooth'});},[runs,events,admission]);
  const files=useChannelFiles(client,expired,fail);
  const filesLocked=busy||submitting||unknown||expired||loading||files.reading;
  const [historyError, setHistoryError] = useState('');
  const historyPending = useRef(false);
  const loadHistory = async () => {
    if (historyPending.current || expired) return;
    historyPending.current = true;
    setHistoryLoading(true);
    try {
      setHistory((await client.sessions()).items);
      setHistoryError('');
    } catch (cause) {
      if (cause instanceof ChannelError && authorizationLost(cause.status,cause.code)) fail(cause);
      else setHistoryError(message(cause));
    } finally {
      historyPending.current = false;
      setHistoryLoading(false);
    }
  };
  const applyRun=(next:AgentRunView)=>setRuns(previous=>[...previous.filter(item=>item.id!==next.id),next].sort((a,b)=>a.createdAt.localeCompare(b.createdAt)));
  useEffect(()=>{
    if(!sessionId||expired||(!working&&admission===null))return;
    const abort=new AbortController();let timer:ReturnType<typeof setTimeout>|undefined,closed=false;
    const poll=async()=>{try{
      if(admission!==null){const state=await client.session(sessionId,abort.signal);if(closed)return;setRuns([...state.runs].sort((a,b)=>a.createdAt.localeCompare(b.createdAt)));setPresentation(state.presentation);if(state.runs.some(item=>!admission.includes(item.id)))setAdmission(null);}
      else if(run){const known=eventsRef.current.filter(item=>item.runId===run.id),after=cursors.current.get(run.id)??known.at(-1)?.eventSequence??'0';const result=await client.events(sessionId,run.id,after,abort.signal);if(closed)return;if(result.nextCursor&&/^\d+$/.test(result.nextCursor))cursors.current.set(run.id,result.nextCursor);setEvents(previous=>[...previous.filter(item=>item.runId!==run.id),...mergeEvents(known,result.items,run.id)]);if(result.run)applyRun(result.run);else{const state=await client.session(sessionId,abort.signal);if(!closed)setRuns([...state.runs].sort((a,b)=>a.createdAt.localeCompare(b.createdAt)));}}
    }catch(cause){if(!closed)fail(cause);}finally{if(!closed)timer=setTimeout(poll,5000);}};
    timer=setTimeout(poll,5000);return()=>{closed=true;abort.abort();if(timer)clearTimeout(timer);};
  },[client,sessionId,run?.id,working,admission,expired]);
  const submitPending=async()=>{
    if(!pending.current||posting.current||expired)return;const request=pending.current,stamp=generation.current;posting.current=true;setSubmitting(true);setError('');
    try{const result=await client.send(request.body,request.key);if(stamp!==generation.current)return;const accepted=result.sessionId??result.run?.sessionId;if(!accepted||(!result.run&&!result.accepted)||result.run&&result.run.sessionId!==accepted)throw new Error('执行服务未返回有效的接收确认。');
      setSessionId(accepted);if(!request.body.sessionId)setPresentation(result.presentation);if(result.run){applyRun(result.run);setAdmission(null);}else setAdmission(runs.map(item=>item.id));pending.current=null;setUnknown(false);files.clear();setInput(value=>value.trim()===request.body.input?'':value);if(historyOpen)void loadHistory();
    }catch(cause){if(stamp===generation.current){const uncertain=submissionUnknown(cause);setUnknown(uncertain);fail(cause);if(!uncertain)pending.current=null;}}
    finally{posting.current=false;if(stamp===generation.current)setSubmitting(false);}
  };
  const send=(event:FormEvent)=>{event.preventDefault();if(!input.trim()||filesLocked||pending.current||posting.current||navigating.current)return;pending.current={key:crypto.randomUUID(),body:{input:input.trim(),...files.payload,...(sessionId?{sessionId}:{})}};void submitPending();};
  const newSession=async()=>{if(posting.current||unknown||expired||navigating.current)return false;navigating.current=true;setLoading(true);setError('');try{const next=await client.presentation();generation.current++;files.clear();setPresentation(next);setSessionId('');setRuns([]);setEvents([]);setAdmission(null);setInput('');return true;}catch(cause){fail(cause);return false;}finally{navigating.current=false;setLoading(false);}};
  const selectSession=async(id:string)=>{if(posting.current||unknown||expired||navigating.current)return false;navigating.current=true;setLoading(true);setError('');try{const state=await client.session(id);generation.current++;files.clear();setPresentation(state.presentation);setRuns([...state.runs].sort((a,b)=>a.createdAt.localeCompare(b.createdAt)));setSessionId(id);setHistoryOpen(false);setAdmission(null);setEvents([]);return true;}catch(cause){fail(cause);return false;}finally{navigating.current=false;setLoading(false);}};
  useEffect(()=>{
    if(!hostConnection)return;
    const listener=async(event:MessageEvent)=>{const command=trustedCommand(event,hostConnection);if(!command)return;
      let receipt=commandReceipts.current.get(command.requestId);
      if(!receipt){receipt=(async()=>{if(expired)return {status:'rejected' as const,code:'CHANNEL_EXPIRED'};if(posting.current||unknown||navigating.current)return {status:'rejected' as const,code:'NAVIGATION_UNAVAILABLE'};
        const ok=command.type==='agent-studio.h5.new-session'?await newSession():await selectSession(command.sessionId);return ok?{status:'ok' as const}:{status:'rejected' as const,code:'NAVIGATION_FAILED'};})();
        commandReceipts.current.set(command.requestId,receipt);if(commandReceipts.current.size>100)commandReceipts.current.delete(commandReceipts.current.keys().next().value!);}
      notifyHost(hostConnection,{type:'agent-studio.h5.ack',requestId:command.requestId,...await receipt});
    };
    window.addEventListener('message',listener);return()=>window.removeEventListener('message',listener);
  },[hostConnection,expired,unknown,client]);
  const cancel=async()=>{if(!run||!activeRun(run)||cancelPending)return;setCancelPending(true);try{await client.cancel(sessionId,run.id);setError('停止请求已提交，等待执行服务确认。');}catch(cause){fail(cause);}finally{setCancelPending(false);}};
  const document=presentation.document;
  return <section className={`chat theme-${document.style}`}>
    <header className="chat-header"><div className="identity"><span className="mark" aria-hidden="true">✦</span><strong>{document.name}</strong></div><div className="header-actions">{document.showHistory&&<button className="icon-button" aria-label="历史会话" onClick={()=>{setHistoryOpen(true);void loadHistory();}}>◷</button>}<button className="icon-button" aria-label="新会话" disabled={submitting||unknown||loading||expired} onClick={()=>void newSession()}>＋</button></div></header>
    <div className="messages" aria-live="polite">{loading?<p role="status">正在读取会话…</p>:!runs.length&&admission===null?<div className="welcome"><span className="mark large" aria-hidden="true">✦</span><h1>{document.title}</h1>{document.description&&<p>{document.description}</p>}<div className="questions">{document.questions.map(question=><button key={question} disabled={expired||unknown} onClick={()=>setInput(question)}>{question}<span aria-hidden="true">↗</span></button>)}</div></div>:runs.map(item=><article className="turn" key={item.id}><div className="user-message">{item.input}
      {!expired && item.sessionId===sessionId && <ChannelDownloads client={client} sessionId={sessionId} runId={item.id} files={item.attachments} fail={fail}/>}
    </div>{replyText(item,events)&&<div className="assistant-message"><RunReply client={client} run={item} text={replyText(item,events)} onAction={(followUp)=>{if(busy||pending.current||expired||posting.current)return;pending.current={key:crypto.randomUUID(),body:{input:followUp,...(sessionId?{sessionId}:{})}};void submitPending();}}/></div>}{!expired && item.sessionId===sessionId && <ChannelDownloads generated client={client} sessionId={sessionId} runId={item.id} files={item.generatedFiles} fail={fail}/>}
    {!activeRun(item)&&item.status!=='succeeded'&&<p className="run-status" role="status">{statusLabels[item.status]}</p>}</article>)}{(busy||submitting)&&<p className="activity" role="status"><span className="activity-dot"/>{submitting?'正在发送…':admission!==null?'已接收，等待回复…':statusLabels[run?.status??'running']}</p>}<div ref={bottom}/></div>
    <footer className="composer-area">{expired?<div role="alert" className="notice"><span>{error||connectionExpired}</span><ReloadButton onReload={reconnect}/></div>:error&&<div role="alert" className="notice">{error}</div>}{unknown&&<div className="notice"><span>提交结果尚未确认。核对会使用原请求编号，不会另建请求。</span><button disabled={submitting||expired} onClick={()=>void submitPending()}>核对原提交</button></div>}{working&&<button className="stop-button" disabled={cancelPending||run?.status==='cancel_requested'||expired} onClick={()=>void cancel()}>停止回复</button>}<ChannelFileNotice draft={files} disabled={filesLocked}/>
    <form className="composer" onSubmit={send}>
      <ChannelFilePicker draft={files} disabled={filesLocked}/>
      <textarea aria-label="消息" placeholder={document.inputPlaceholder} value={input} maxLength={32768} rows={1} disabled={expired||loading} onChange={e=>setInput(e.target.value)} onKeyDown={e=>{if(e.key==='Enter'&&!e.shiftKey&&!e.nativeEvent.isComposing){e.preventDefault();e.currentTarget.form?.requestSubmit();}}}/><button className="send-button" aria-label="发送消息" disabled={!input.trim()||filesLocked} type="submit">↑</button></form></footer>
    {historyOpen&&!expired&&<div className="modal-backdrop" onClick={()=>setHistoryOpen(false)}><section className="history" role="dialog" aria-modal="true" aria-labelledby="history-title" onClick={e=>e.stopPropagation()}><header><h2 id="history-title">历史会话</h2><button aria-label="关闭历史" onClick={()=>setHistoryOpen(false)}>×</button></header>
      {historyError?<div className="notice" role="alert"><span>{historyError}</span><ReloadButton onReload={loadHistory} busy={historyLoading}/></div>
        :historyLoading?<p role="status">正在读取…</p>:history.length?history.map(item=><button className="history-item" key={item.sessionId} disabled={unknown||submitting} onClick={()=>void selectSession(item.sessionId)}>{new Date(item.createdAt).toLocaleString('zh-CN')}<span>继续对话 →</span></button>):<p>还没有会话记录</p>}
    </section></div>}
  </section>;
}
