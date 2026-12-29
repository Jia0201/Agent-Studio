import {lazy,memo,Suspense,useEffect,useEffectEvent,useLayoutEffect,useRef,useState,type RefObject} from 'react';
import {ScriptApproval} from '@/components/ScriptApproval';
import {HistoryDrawer} from '@/components/HistoryDrawer';
import {ReloadButton} from '@/components/ReloadButton';
import {connectionExpired, serviceUnavailable} from '@/lib/feedback';
import {useChat} from '@/lib/useChat';
import {useHomeIcon} from '@/lib/useHomeIcon';
import {useReplyText} from '@/lib/useReplyText';
import {ChannelDownloads,ChannelFileNotice,ChannelFilePicker,OutgoingMessage,PendingFiles} from '@/components/SessionFiles';
import {notifyHost,trustedCommand,type HostConnection} from '@/lib/host-control';
import {allowedParentOrigins,isTrustedPreview,parentOriginForUrl,PROTOCOL_VERSION} from '@/lib/protocol';
import {ChannelClient,ChannelError,failureLabels,authorizationLost,activeRun,message,type AgentRunView,type MobilePresentation,type MobileSessionSummary} from '@/lib/channel';

function PlainReply({text, unavailable}: {text: string; unavailable?: boolean}) {
  const prose = text.split(/```(?:a2ui|json)|^\s*[\[{]/i, 1)[0];
  return <span className="plain-reply">{prose || (unavailable ? '回复暂时无法显示，请重新打开会话。' : '正在加载回复…')}</span>;
}
const loadReply = () => import('@/components/ResultCards').then(({RunReply}) => ({default:RunReply}),
  () => ({default: ({text}: {text:string}) => <PlainReply text={text} unavailable/>}));
const RunReply = lazy(loadReply);
const parentOrigins=allowedParentOrigins(import.meta.env.VITE_STUDIO_PARENT_ORIGINS??'http://127.0.0.1:5180');
const statusLabels:Record<string,string>={queued:'等待执行',dispatching:'正在接收',running:'正在回复',waiting_input:'等待输入',waiting_tool_confirmation:'等待操作确认',cancel_requested:'正在停止',succeeded:'已完成',failed:serviceUnavailable,cancelled:'已停止',timed_out:'执行超时',unknown:'结果未知'};
export function App(){const [epoch,setEpoch]=useState(0);return <ConnectionGate key={epoch} retrying={epoch>0} reconnect={()=>setEpoch(v=>v+1)}/>;}
function ConnectionGate({reconnect,retrying}:{reconnect:()=>void;retrying:boolean}){
  const [connection,setConnection]=useState<{client:ChannelClient;presentation:MobilePresentation;expiresAt:string;hostConnection?:HostConnection}|null>(null),[error,setError]=useState(''),[connecting,setConnecting]=useState(false);
  useEffect(()=>{
    const path=window.location.pathname,external=/^\/e\/([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})\/?$/.exec(path),preview=/^\/preview\/([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})\/?$/.exec(path);
    const client=new ChannelClient(undefined,preview?'experience-preview':external?'experience':'preview-legacy');let closed=false,consumed=false,listener:((event:MessageEvent)=>void)|undefined;
    const connect=async()=>{try{
      if (external) {
        // The document response already enforces the server's frame-ancestors policy.
        setConnecting(true);
        const result = await client.guest(external[1]);
        if (!closed) setConnection({client, ...result});
        return;
      }
      const origin = parentOriginForUrl(window.location.search, parentOrigins);
      const host = window.parent !== window ? window.parent : window.opener;
      if (!origin || !host) {
        setError('请从已授权的 Agent Studio 对话入口打开。');
        return;
      }
      const nonce=crypto.randomUUID(),hostConnection={host,origin,nonce};
      listener = event => {
        if (consumed || !isTrustedPreview(event, host, origin, nonce, preview?.[1])) return;
        consumed = true;
        window.removeEventListener('message', listener!);
        try {
          const result = client.connectPreview(event.data.access);
          if (closed) return;
          host.postMessage({type:'agent-studio.h5.connected',protocolVersion:PROTOCOL_VERSION,nonce}, origin);
          setConnection({client,...result,hostConnection});
        } catch (cause) {
          if (closed) return;
          host.postMessage({type:'agent-studio.h5.error',protocolVersion:PROTOCOL_VERSION,nonce}, origin);
          setError(message(cause));
        }
      };
      window.addEventListener('message',listener);host.postMessage({type:'agent-studio.h5.ready',protocolVersion:PROTOCOL_VERSION,nonce,...(preview?{experienceId:preview[1]}:{})},origin);
    }catch(cause){if(!closed)setError(message(cause));}finally{if(!closed)setConnecting(false);}};
    void connect();return()=>{closed=true;if(listener)window.removeEventListener('message',listener);client.clear();};
  },[]);
  return connection?<Chat {...connection} reconnect={reconnect}/>:<section className="connection">
    <span className="mark" aria-hidden="true">✦</span><h1>Agent Studio</h1>
    {error?<p role="alert">{error}</p>:<p role="status">{connecting?'正在连接对话…':'正在等待安全连接…'}</p>}
    {(error||retrying)&&<ReloadButton onReload={reconnect} busy={!error}/>}
  </section>;
}
type TurnActions = {send: (followUp: string) => Promise<void>; fail: (cause: unknown) => void; followReply: () => void};

// Pass a stable dispatcher so streaming one answer never rebuilds previous Markdown or card surfaces.
const Turn = memo(function Turn({client, item, authorized, selected, text: received, actions, pendingFiles}: {
  client: ChannelClient; item: AgentRunView; authorized: boolean; selected: boolean;
  text?: string; actions: RefObject<TurnActions>; pendingFiles?: Pick<File, 'name'|'size'>[];
}) {
  const fail = (cause: unknown) => actions.current.fail(cause);
  const {sessionId} = item;
  // A completed turn loaded from history never replays. The live turn can finish its last few letters.
  const [startedLive] = useState(() => activeRun(item));
  const animate = startedLive && selected && authorized && client.streamsReplies &&
    ['queued', 'dispatching', 'running', 'succeeded'].includes(item.status);
  const text = useReplyText(received ?? '', animate);
  const article = useRef<HTMLElement>(null);
  useLayoutEffect(() => {
    if (!selected || !article.current) return;
    // Follow new lines and loaded cards without forcing layout for each character.
    const observer = new ResizeObserver(() => actions.current.followReply());
    observer.observe(article.current);
    return () => observer.disconnect();
  }, [actions, selected]);
  return <article className="turn" ref={article}>
    <div className="user-message">{item.input}</div>
    {authorized && pendingFiles && !item.attachments?.length && <PendingFiles files={pendingFiles}/>}
    {authorized && <ChannelDownloads client={client} sessionId={sessionId} runId={item.id} files={item.attachments} fail={fail}/>}
    {text && <div className="assistant-message">
      <Suspense fallback={<PlainReply text={text}/>}>
        <RunReply client={client} run={item} text={text} onAction={followUp => void actions.current.send(followUp)}/>
      </Suspense>
    </div>}
    {authorized && selected && item.status === 'waiting_tool_confirmation' && item.scriptApproval &&
      <ScriptApproval key={item.scriptApproval.approvalId} client={client} run={item} ticket={item.scriptApproval} fail={fail}/>}
    {authorized && <ChannelDownloads generated client={client} sessionId={sessionId} runId={item.id} files={item.generatedFiles} fail={fail}/>}
    {!activeRun(item) && item.status !== 'succeeded' && <p className="run-status" role="status">{item.status === 'failed' && item.failureReason && Object.prototype.hasOwnProperty.call(failureLabels,item.failureReason)
        ? failureLabels[item.failureReason] : statusLabels[item.status]}</p>}
  </article>;
});

function Chat({client, presentation, expiresAt, reconnect, hostConnection}: {
  client: ChannelClient; presentation: MobilePresentation; expiresAt: string;
  reconnect: () => void; hostConnection?: HostConnection;
}) {
  const chat = useChat(client, presentation, expiresAt);
  const {sessionId, runs, run, working, files, filesLocked, expired, fail, loading, feed, outgoing} = chat;
  const document = chat.presentation.document;
  const icon = useHomeIcon(client, presentation, chat.presentation, sessionId, expired);
  const mark = icon ? <img src={icon.src} alt="" onError={icon.onError}/> : '✦';
  const [history, setHistory] = useState<MobileSessionSummary[]>([]);
  const [historyOpen, setHistoryOpen] = useState(false);
  const [historyLoading, setHistoryLoading] = useState(false);
  const [historyError, setHistoryError] = useState('');
  const [historyRetry, setHistoryRetry] = useState(0);
  const commandReceipts = useRef(new Map<string,Promise<{status:'ok'|'rejected';code?:string}>>());
  const messages = useRef<HTMLDivElement>(null);
  const follow = useRef(true);
  function followReply() {
    const element = messages.current;
    if (element && follow.current) element.scrollTop = element.scrollHeight;
  }
  const actions = useRef<TurnActions>({send, fail, followReply});
  useLayoutEffect(() => { actions.current = {send, fail, followReply}; });
  const currentText = run?.result?.text ?? (feed.reply?.runId === run?.id ? feed.reply?.text : undefined);
  useEffect(() => {
    if (working || outgoing) void loadReply();
  }, [working, outgoing]);
  useEffect(followReply, [run?.id, run?.status, outgoing, loading]);

  const reportHistoryFailure = useEffectEvent(fail);
  useEffect(() => {
    if (!historyOpen || expired) return;
    const controller = new AbortController();
    const {signal} = controller;
    setHistoryLoading(true);
    setHistoryError('');
    void client.sessions(signal).then(result => {
      if (!signal.aborted) setHistory(result.items);
    }).catch(cause => {
      if (signal.aborted) return;
      if (cause instanceof ChannelError && authorizationLost(cause.status,cause.code)) reportHistoryFailure(cause);
      else setHistoryError(message(cause));
    }).finally(() => {
      if (!signal.aborted) setHistoryLoading(false);
    });
    return () => controller.abort();
  }, [client, historyOpen, expired, sessionId, historyRetry]);

  async function navigate(id?: string) {
    follow.current = true;
    const ok = await chat.navigate(id);
    if (ok) setHistoryOpen(false);
    return ok;
  }

  const onCommand = useEffectEvent(async (event: MessageEvent) => {
    if (!hostConnection) return;
    const command = trustedCommand(event, hostConnection);
    if (!command) return;
    let receipt = commandReceipts.current.get(command.requestId);
    if (!receipt) {
      receipt = (async () => {
        if (expired) return {status:'rejected' as const, code:'CHANNEL_EXPIRED'};
        if (chat.navigationLocked) return {status:'rejected' as const, code:'NAVIGATION_UNAVAILABLE'};
        const ok = await navigate(command.type === 'agent-studio.h5.new-session' ? undefined : command.sessionId);
        return ok ? {status:'ok' as const} : {status:'rejected' as const, code:'NAVIGATION_FAILED'};
      })();
      commandReceipts.current.set(command.requestId, receipt);
      if (commandReceipts.current.size > 100) commandReceipts.current.delete(commandReceipts.current.keys().next().value!);
    }
    notifyHost(hostConnection, {type:'agent-studio.h5.ack', requestId:command.requestId, ...await receipt});
  });
  useEffect(() => {
    if (!hostConnection) return;
    const listener = (event: MessageEvent) => void onCommand(event);
    window.addEventListener('message', listener);
    return () => window.removeEventListener('message', listener);
  }, [hostConnection]);
  useEffect(() => {
    notifyHost(hostConnection, {type:'agent-studio.h5.session-changed', sessionId:sessionId || null});
  }, [hostConnection, sessionId]);
  useEffect(() => {
    if (sessionId) notifyHost(hostConnection, {type:'agent-studio.h5.run-changed', sessionId, runId:run?.id ?? null, status:run?.status});
  }, [hostConnection, sessionId, run?.id, run?.status]);
  useEffect(() => {
    if (expired) notifyHost(hostConnection, {type:'agent-studio.h5.authorization-expired', code:'CHANNEL_EXPIRED'});
  }, [hostConnection, expired]);

  async function send(followUp?: string) {
    follow.current = true;
    await chat.send(followUp);
  }
  const activity = chat.submitting ? '正在发送…' : outgoing && !chat.unknown ? '已接收，等待回复…'
    : working && run && !(currentText && run.status === 'running') ? statusLabels[run.status] : null;
  return <section className={`chat theme-${document.style}`}>
    <header className="chat-header">
      <div className="identity"><span className="mark" aria-hidden="true">{mark}</span><strong>{document.name}</strong></div>
      <div className="header-actions">
        {document.showHistory && !expired && <HistoryDrawer open={historyOpen} onOpenChange={setHistoryOpen}>
          {historyError ? <div className="notice" role="alert"><span>{historyError}</span><ReloadButton onReload={() => setHistoryRetry(value => value + 1)} busy={historyLoading}/></div>
            : historyLoading ? <p role="status">正在读取…</p>
            : history.length ? history.map(item => <button className="history-item" key={item.sessionId} disabled={chat.navigationLocked}
              aria-current={sessionId === item.sessionId} onClick={() => void navigate(item.sessionId)}>
              {new Date(item.createdAt).toLocaleString('zh-CN')}<span>继续对话 →</span>
            </button>) : <p>还没有会话记录</p>}
        </HistoryDrawer>}
        <button className="icon-button" aria-label="新会话" disabled={chat.navigationLocked} onClick={() => void navigate()}>＋</button>
      </div>
    </header>
    <div className="messages" aria-live="polite" ref={messages} onScroll={event => {
      const el = event.currentTarget;
      follow.current = el.scrollHeight - el.clientHeight - el.scrollTop < 80;
    }}>
      {loading ? <p role="status">正在读取会话…</p>
        : !runs.length && !outgoing ? <div className="welcome">
          <span className="mark large" aria-hidden="true">{mark}</span><h1>{document.title}</h1>
          {document.description && <p>{document.description}</p>}
          <div className="questions">{document.questions.map(question => <button key={question} type="button"
            disabled={filesLocked || !question.trim()} onClick={() => void send(question)}>{question}<span aria-hidden="true">↗</span>
          </button>)}</div>
        </div> : <>
          {runs.map(item => <Turn key={item.id} client={client} item={item} selected={item === run}
            text={item === run ? currentText : item.result?.text} actions={actions}
            pendingFiles={item === run && working ? chat.pendingFiles : undefined}
            authorized={!expired && item.sessionId === sessionId}/>)}
          {outgoing && <OutgoingMessage {...outgoing}/>}
          {activity && !feed.issue && !expired && <p className="activity" role="status"><span className="activity-dot"/>{activity}</p>}
        </>}
    </div>
    <footer className="composer-area">
      {expired ? <div role="alert" className="notice"><span>{chat.error || connectionExpired}</span><ReloadButton onReload={reconnect}/></div>
        : chat.error && <div role="alert" className="notice">{chat.error}</div>}
      {chat.unknown && !expired && <div className="notice" role="alert"><span>提交结果尚未确认。</span>
        <button onClick={() => void chat.reconcile()}>核对原提交</button></div>}
      {feed.issue && !expired && <div className="notice" role="alert"><span>{feed.issue}</span>
        <button onClick={feed.retry}>继续查询</button></div>}
      {!chat.hideDraft && <ChannelFileNotice draft={files} disabled={filesLocked}/>}
      <form className="composer" onSubmit={event => {event.preventDefault(); void send();}}>
        <ChannelFilePicker draft={files} disabled={filesLocked}/>
        <textarea aria-label="消息" placeholder={document.inputPlaceholder} value={chat.input} maxLength={32768}
          rows={1} disabled={expired || loading || chat.hideDraft} onChange={e => chat.setInput(e.target.value)}
          onKeyDown={e => {
            if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) {
              e.preventDefault();
              e.currentTarget.form?.requestSubmit();
            }
          }}/>
        {working ? <button type="button" className="send-button" aria-label="停止回复" title="停止回复"
          disabled={chat.cancelPending || run?.status === 'cancel_requested' || expired || loading} onClick={() => void chat.cancel()}>
          <svg aria-hidden="true" width="16" height="16" viewBox="0 0 16 16"><rect x="2" y="2" width="12" height="12" rx="2" fill="currentColor"/></svg>
        </button> : <button className="send-button" aria-label="发送消息" disabled={!chat.input.trim() || filesLocked} type="submit">↑</button>}
      </form>
    </footer>
  </section>;
}
