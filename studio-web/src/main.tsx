import React,{useEffect,useRef,useState} from 'react';
import {createRoot} from 'react-dom/client';
import {Bot,Plus,Save,Send,ArrowLeft,Activity,Settings2,RefreshCw} from 'lucide-react';
import {Select} from './ui';
import {AgentWorkspaceShell} from './AgentWorkspaceShell';
import {api,key,type Configuration,type Definition,type Evidence,type Event,type Resources,type Session} from './api';
import {eventText,eventType,mergeEvents,runEvents,traceNodes} from './evidence';
import './styles.css';

const blank=():Definition=>({schemaVersion:'agent-definition/1',name:'',entryMemberKey:'main',members:[{key:'main',name:'',model:null,systemPrompt:'',parameters:{},skills:[],mcpBindings:[],allowTargets:[]}],limits:{maxIterations:4,timeoutMs:30000}});
const sections=[{id:'configure',label:'配置'},{id:'chat',label:'对话'}];
let unsavedChanges=false;
function App(){
 if(location.hash.startsWith('#/debug/')){const [path,query='']=location.hash.slice(1).split('?');const params=new URLSearchParams(query);params.set('run',path.split('/')[2]);location.replace('/#/observability/debug?'+params.toString());return null;}
 const [route,setRoute]=useState(location.hash.slice(1)||'/agents');
 useEffect(()=>{const update=()=>setRoute(location.hash.slice(1)||'/agents');window.addEventListener('hashchange',update);return()=>window.removeEventListener('hashchange',update);},[]);
 const navigate=(path:string)=>{if(unsavedChanges&&!window.confirm('有未保存的修改，确认离开？'))return;location.hash=path;};
 const debug=route.startsWith('/debug/');
 return <div className="app"><aside className="navigation"><div className="brand"><Bot/>Agent Studio</div><span className="nav-label">建设</span><button className={!debug?'active':''} onClick={()=>navigate('/agents')}><Bot/>Agent 操场</button><span className="nav-label">观测</span><span className={debug?'nav-current':'nav-disabled'}><Activity/>Debug</span><footer>隔离测试空间<span>受控模型与只读测试工具</span></footer></aside><main className="main">{debug?<Debug route={route} navigate={navigate}/>:<Workspace key={route} route={route} navigate={navigate}/>}</main></div>;
}
function Workspace({route,navigate}:{route:string;navigate:(path:string)=>void}){
 const parts=route.split('?')[0].split('/'),id=parts[2],tab=parts[3]??'configure';const query=new URLSearchParams(route.split('?')[1]);
 const [items,setItems]=useState<{id:string;name:string;revision:string}[]>([]),[saved,setSaved]=useState<Configuration|null>(null),[definition,setDefinition]=useState<Definition>(blank),[resources,setResources]=useState<Resources>({models:[],mcpBindings:[]});
 const [error,setError]=useState(''),[busy,setBusy]=useState(false),[loaded,setLoaded]=useState(false);
 const [session,setSession]=useState<Session|null>(null),[events,setEvents]=useState<Event[]>([]),[text,setText]=useState(''),[running,setRunning]=useState(false),[runId,setRunId]=useState('');
 const stream=useRef<AbortController|null>(null),cursor=useRef('0');
 const dirty=loaded && JSON.stringify(definition)!==JSON.stringify(saved?.definition??blank());
 useEffect(()=>{let alive=true;(async()=>{try{
  if(!id){const list=await api<typeof items>('/agents');if(alive)setItems(list);}
  else {const [config,catalog]=await Promise.all([id==='new'?Promise.resolve(null):api<Configuration>('/agents/'+id),api<Resources>('/resources'+(id==='new'?'':'?agentId='+id))]);if(alive){setSaved(config);setDefinition(config?.definition??blank());setResources(catalog);}}
  if(alive)setLoaded(true);
 }catch(e){if(alive)setError(String(e instanceof Error?e.message:e));}})();return()=>{alive=false;stream.current?.abort();};},[id]);
 useEffect(()=>{unsavedChanges=dirty;if(!dirty)return;const guard=(event:BeforeUnloadEvent)=>event.preventDefault();window.addEventListener('beforeunload',guard);return()=>{unsavedChanges=false;window.removeEventListener('beforeunload',guard);};},[dirty]);
 const leave=(path:string)=>navigate(path);
 const edit=(change:(d:Definition)=>void)=>{setDefinition(current=>{const next=structuredClone(current);change(next);return next;});};
 async function save(openChat=false){setError('');setBusy(true);try{
   const config=await api<Configuration>(saved?'/agents/'+saved.id+'?expectedRevision='+saved.revision:'/agents',saved?'PUT':'POST',definition,key());setSaved(config);setDefinition(config.definition);unsavedChanges=false;
   if(openChat){const created=await api<Session>('/sessions','POST',{agentId:config.id,configurationRevision:config.revision},key());navigate('/agents/'+config.id+'/chat?session='+created.id);}
   else navigate('/agents/'+config.id+'/configure');
 }catch(e){setError((e as Error).message);}finally{setBusy(false);}}
 async function loadEvidence(current:Session){const evidence=await api<Evidence>('/sessions/'+current.id+'/evidence');const last=evidence.runtimeEvents.filter(e=>eventType(e)==='session.run_started').at(-1);setRunId(String(last?.payload?.run_id??''));return evidence;}
 async function follow(current:Session){stream.current?.abort();const controller=new AbortController();stream.current=controller;setRunning(true);
  try{const response=await fetch('/v2/sessions/'+current.id+'/events/stream?after='+cursor.current,{signal:controller.signal});if(!response.ok||!response.body)throw new Error('事件连接失败，请刷新状态');const reader=response.body.getReader(),decoder=new TextDecoder();let pending='';
   while(true){const {value,done}=await reader.read();if(done)break;pending+=decoder.decode(value,{stream:true});let boundary;
    while((boundary=pending.indexOf('\n\n'))>=0){const frame=pending.slice(0,boundary);pending=pending.slice(boundary+2);const line=frame.split('\n').find(line=>line.startsWith('data:'));if(!line)continue;const event=JSON.parse(line.slice(5)) as Event;cursor.current=String(event.seq);setEvents(old=>mergeEvents(old,[event]));
     if(eventType(event)==='session.run_started')void loadEvidence(current).catch(e=>setError(e.message));
     if(['session.status_idle','session.error'].includes(eventType(event))){controller.abort();setRunning(false);await loadEvidence(current);return;}
    }
   }
   throw new Error('事件连接已断开；运行可能仍在继续，请刷新状态。');
  }catch(e){if(!controller.signal.aborted){setError((e as Error).message);setRunning(false);}}
 }
 useEffect(()=>{const sessionId=query.get('session');if(tab!=='chat'||!sessionId)return;let alive=true;(async()=>{try{
  const current=await api<Session>('/sessions/'+sessionId);const page=await api<Event[]>('/sessions/'+sessionId+'/events?after=0');if(!alive)return;setSession(current);setEvents(page);cursor.current=String(page.at(-1)?.seq??'0');
  if(page.length){await loadEvidence(current);const last=eventType(page.at(-1)!);if(!['session.status_idle','session.error'].includes(last))void follow(current);}
 }catch(e){if(alive)setError((e as Error).message);}})();return()=>{alive=false;stream.current?.abort();};},[tab]);
 async function send(){if(!text.trim()||running||busy||!saved)return;setBusy(true);setError('');let current=session;try{
  if(!current){current=await api<Session>('/sessions','POST',{agentId:saved.id,configurationRevision:saved.revision},key());setSession(current);history.replaceState(null,'','#/agents/'+saved.id+'/chat?session='+current.id);}
  await api('/sessions/'+current.id+'/messages','POST',{text},key());setText('');void follow(current);
 }catch(e){setError((e as Error).message);setRunning(false);if(current)void follow(current);}finally{setBusy(false);}}
 if(!id)return <AgentWorkspaceShell title="Agent 操场" actions={[{label:'新建 Agent',kind:'primary',icon:<Plus/>,onClick:()=>navigate('/agents/new')}]}><div className="content">{error&&<p role="alert" className="error">{error}</p>}<div className="toolbar"><span>智能体</span><span className="muted">{items.length} 项</span><button onClick={()=>api<typeof items>('/agents').then(setItems).catch(e=>setError(e.message))}><RefreshCw/>刷新</button></div><div className="cards">{items.map(item=><button className="agent-card" key={item.id} onClick={()=>navigate('/agents/'+item.id+'/configure')}><Bot/><strong>{item.name}</strong><span className="muted">已保存 · 等待发布</span><span>打开应用 →</span></button>)}</div>{loaded&&!items.length&&<p className="muted">暂无智能体，点击“新建 Agent”开始配置。</p>}</div></AgentWorkspaceShell>;
 const member=definition.members[0];
 return <AgentWorkspaceShell title={definition.name||'新建 Agent'} eyebrow="Agent 操场" leading={<button className="as-button" onClick={()=>leave('/agents')}><ArrowLeft/>返回</button>} sections={sections} activeSection={tab} onSectionChange={section=>leave('/agents/'+id+'/'+section)} actions={tab==='configure'?[{label:busy?'正在保存…':'保存',icon:<Save/>,disabled:busy||!definition.name.trim(),onClick:()=>void save()},{label:'保存并试运行',kind:'primary',disabled:busy||!definition.name.trim()||!member.model||!member.systemPrompt.trim(),onClick:()=>void save(true)}]:[]}>
 {error&&<div className="error" role="alert">{error}</div>}
 {tab==='configure'?<div className="form-scroll"><form onSubmit={e=>{e.preventDefault();void save();}}><label>名称<input value={definition.name} maxLength={128} onChange={e=>edit(d=>{d.name=e.target.value;d.members[0].name=e.target.value;})}/></label><label>模型<Select aria-label="模型" value={member.model?.id??''} onValueChange={id=>edit(d=>{d.members[0].model=resources.models.find(m=>m.id===id)?{id,revision:resources.models.find(m=>m.id===id)!.revision}:null;})}><option value="">选择已配置模型</option>{resources.models.map(model=><option key={model.id} value={model.id}>{model.name} · 受控测试</option>)}</Select></label><label>指令<textarea rows={6} value={member.systemPrompt} onChange={e=>edit(d=>{d.members[0].systemPrompt=e.target.value;})} placeholder="描述智能体的职责、任务及限制"/></label>
 <details><summary>MCP 与 Skills <span>{member.mcpBindings.length} 个连接 · {member.skills.length} 个 Skill</span></summary><div className="advanced">{resources.mcpBindings.map(binding=><label className="check" key={binding.id}><input type="checkbox" checked={member.mcpBindings.some(pin=>pin.id===binding.id)} onChange={e=>edit(d=>{d.members[0].mcpBindings=e.target.checked?[...d.members[0].mcpBindings,{id:binding.id,revision:binding.revision}]:d.members[0].mcpBindings.filter(pin=>pin.id!==binding.id);})}/>{binding.name}<span className="muted">{binding.tools.join('、')} · 只读</span></label>)}{!resources.mcpBindings.length&&<p className="muted">当前应用暂无已授权 MCP 连接。</p>}<p className="muted">Skills：当前执行入口暂未开放。</p></div></details>
 <details><summary><Settings2/>高级配置 <span>模型参数、轮数与限制</span></summary><div className="advanced grid">{['temperature','top_p','max_tokens'].map(name=><label key={name}>{name}<input type="number" step="any" value={member.parameters[name]??''} placeholder="不发送" onChange={e=>edit(d=>{if(e.target.value==='')delete d.members[0].parameters[name];else d.members[0].parameters[name]=Number(e.target.value);})}/></label>)}<label>最大推理轮数<input type="number" min={1} max={32} value={definition.limits.maxIterations} onChange={e=>edit(d=>{d.limits.maxIterations=Number(e.target.value);})}/></label><p className="muted">自定义总超时、用量预算和记忆策略暂未开放。</p></div></details>
 <details><summary>协作成员 <span>{definition.members.length} 个成员</span></summary><div className="advanced muted">当前 Java 执行入口仅开放单智能体；已有成员配置会保留。</div></details><div className="form-status">{dirty?'有未保存的修改':'已保存配置'}{saved&&<span className="muted">保存时间 {new Date(saved.createdAt).toLocaleString()}</span>}</div></form></div>:<div className="conversation"><div className="conversation-top"><span>{session?'会话 '+session.id.slice(0,8):'新会话'}</span><span className="status">{running?'运行中':events.length?'运行记录':'尚未开始'}</span>{session&&<button onClick={()=>loadEvidence(session).then(e=>{setEvents(e.officialEvents);cursor.current=String(e.officialEvents.at(-1)?.seq??'0');}).catch(e=>setError(e.message))}><RefreshCw/>刷新状态</button>}{runId&&session&&<button onClick={()=>navigate('/debug/'+runId+'?session='+session.id)}><Activity/>查看 Debug</button>}<button disabled={running||busy} onClick={()=>{stream.current?.abort();setSession(null);setEvents([]);cursor.current='0';setRunId('');navigate('/agents/'+id+'/chat');}}>新会话</button></div><div className="messages">{events.filter(e=>['user.message','agent.message','session.error'].includes(eventType(e))).map(e=><div className={'message '+(eventType(e)==='user.message'?'user':'assistant')} key={e.seq}><span>{eventType(e)==='user.message'?'你':definition.name}</span><p>{eventText(e)||'本次运行发生错误，请查看 Debug。'}</p></div>)}</div><div className="composer"><textarea aria-label="发送消息" placeholder="输入消息" value={text} onChange={e=>setText(e.target.value)} onKeyDown={e=>{if(e.key==='Enter'&&!e.shiftKey&&!e.nativeEvent.isComposing){e.preventDefault();void send();}}}/><button aria-label="发送" disabled={busy||running||!text.trim()} onClick={()=>void send()}><Send/></button></div></div>}
 </AgentWorkspaceShell>;
}
function Debug({route,navigate}:{route:string;navigate:(path:string)=>void}){
 const runId=route.split('?')[0].split('/')[2],sessionId=new URLSearchParams(route.split('?')[1]).get('session');
 const [evidence,setEvidence]=useState<Evidence|null>(null),[error,setError]=useState(''),[selected,setSelected]=useState('');
 const refresh=()=>{if(sessionId)api<Evidence>('/sessions/'+sessionId+'/evidence').then(setEvidence).catch(e=>setError(e.message));else setError('缺少会话定位信息');};useEffect(refresh,[sessionId]);
 const events=runEvents(evidence?.runtimeEvents??[],runId),nodes=traceNodes(events),node=nodes.find(n=>n.id===selected)??nodes[0],root=nodes[0];
 return <AgentWorkspaceShell title={evidence?.configuration.definition.name??'Debug'} eyebrow="Debug" leading={<button className="as-button" disabled={!evidence} onClick={()=>evidence&&navigate('/agents/'+evidence.session.agentId+'/chat?session='+evidence.session.id)}><ArrowLeft/>返回对话</button>} actions={[{label:'刷新',icon:<RefreshCw/>,onClick:refresh}]}><div className="debug-scroll">{error&&<p className="error" role="alert">{error}</p>}<div className="run-summary"><span>Run <code>{runId}</code></span><span>事件区间 {root?.start!==undefined&&root.end!==undefined?((root.end-root.start)/1000).toFixed(2)+' s':'未采集'}</span><span>Attempt：未采集</span></div>{evidence&&!events.length&&<p className="error">该会话未找到对应运行，未加载其他运行代替。</p>}<div className="debug-grid"><section className="trace"><div className="toolbar">调用记录与时间轴 <span className="muted">父子关系未采集</span></div>{nodes.map(n=><button key={n.id} className={'trace-row '+(node?.id===n.id?'selected':'')} onClick={()=>setSelected(n.id)}><span>{n.kind==='agent'?<Bot/>:<Activity/>}<strong>{n.label}</strong><small>{n.kind} · {n.id.slice(0,12)}</small></span><span className="timeline">{n.start!==undefined&&n.end!==undefined&&root?.start!==undefined&&root.end!==undefined?<i style={{marginLeft:Math.max(0,(n.start-root.start)/(root.end-root.start)*100)+'%',width:Math.max(1,(n.end-n.start)/(root.end-root.start)*100)+'%'}}/>:<small>调用关联或结束时间未采集</small>}</span></button>)}</section><section className="node-details"><strong>{node?.label??'选择调用记录'}</strong><dl><dt>调用 ID</dt><dd>{node?.kind==='tool'?node.id:'未采集'}</dd><dt>父调用 ID</dt><dd>未采集</dd><dt>模型请求快照</dt><dd>未采集</dd><dt>记忆读写证据</dt><dd>未采集</dd><dt>模型内部推理</dt><dd>未返回</dd></dl>{node?.events.map(e=><details key={e.seq} open={node.kind==='tool'||node.kind==='output'}><summary>{eventType(e)}</summary><pre>{JSON.stringify(e.payload??e,null,2)}</pre></details>)}</section></div><details className="raw-events"><summary>原始运行事件 · {events.length} 条</summary><pre>{JSON.stringify(events,null,2)}</pre></details></div></AgentWorkspaceShell>;
}
createRoot(document.getElementById('root')!).render(<App/>);
