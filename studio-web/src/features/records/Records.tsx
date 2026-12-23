import { ENABLE_VECTOR, isVectorOperation } from '@/shared/config/features';
import { AssetLibrary } from '@/features/assets/AssetLibrary';
import { useEffect, useState } from 'react';
import { createPortal } from 'react-dom';
import { useQuery } from '@tanstack/react-query';
import { Download, Paperclip, Search } from 'lucide-react';
import { Button, Empty, ErrorMessage, Input, RefreshButton, Select } from '@/shared/ui';
import { operationLabels, statusLabels, type RunView, type Submit } from '@agent-studio/contracts/legacy/index';
import { api, downloadJson, errorText, formatDate, formatUsage, type Conversation, type Credential, type Deployment, type Experiment, type Provider, type UsageRecord, type UsageReport } from '@/shared/api/client';
import {commitStudioLocation,currentFullPath,currentPathname,currentSearchParams,subscribeLocationChange} from '@/router';
import { Metric } from './ObservationMetrics';
import { WorkbenchTopbar, type WorkbenchTopbarProps } from '@/layout/WorkbenchTopbar';

type Props={embedded?:boolean;active?:boolean;toolbarHost?:HTMLElement|null;refreshSignal?:number;topbar:WorkbenchTopbarProps;route:'history'|'usage';providers?:Provider[];credentials?:Credential[];deployments:Deployment[];notify:(message:string)=>void;onRestore:(id:string,runs:RunView[])=>void;onReplay:(snapshot:Submit)=>void;onInspect:(run:RunView,attemptId?:string)=>void};
function total(records:UsageRecord[],key:'inputTokens'|'outputTokens'|'totalTokens'|'images'){const known=records.flatMap(record=>record.usage?.[key]!=null?[record.usage[key]!]:[]);return known.length?known.reduce((sum,value)=>sum+BigInt(value),0n).toString():null;}
export function Records(props:Props){
  const [libraryOpen, setLibraryOpen] = useState(false);
  useEffect(() => {
    if (props.active === false || props.route !== 'history') setLibraryOpen(false);
  }, [props.active, props.route]);
  const [inspected,setInspected]=useState<RunView|null>(null);
  const currentQuery=()=>currentSearchParams();
  const stored=(key:string,fallback='')=>currentQuery().get(key)??fallback;
  const [tab,setTab]=useState<'conversations'|'experiments'|'requests'>(()=>{const value=stored('recordType','conversations');return ['conversations','experiments','requests'].includes(value)?value as 'conversations':'conversations';}),[group,setGroup]=useState<'model'|'operation'|'records'>(()=>{const value=stored('group','model');return ['model','operation','records'].includes(value)?value as 'model':'model';});
  const [search,setSearch]=useState(()=>stored('search')),[providerId,setProviderId]=useState(()=>stored('providerId')),[deploymentId,setDeploymentId]=useState(()=>stored('deploymentId')),[status,setStatus]=useState(()=>stored('status')),[from,setFrom]=useState(()=>stored('from')),[to,setTo]=useState(()=>stored('to')),[busy,setBusy]=useState('');
  useEffect(()=>{
    if(!props.embedded||props.active===false)return;
    const restore=()=>{
      const path=currentPathname(),expected=props.route==='history'?'/observability/history':'/observability/usage';
      if(path!==expected)return;
      const q=currentQuery(),recordType=q.get('recordType')??'conversations',nextGroup=q.get('group')??'model';
      setTab(['conversations','experiments','requests'].includes(recordType)?recordType as typeof tab:'conversations');
      setGroup(['model','operation','records'].includes(nextGroup)?nextGroup as typeof group:'model');
      setSearch(q.get('search')??'');setStatus(q.get('status')??'');setProviderId(q.get('providerId')??'');setDeploymentId(q.get('deploymentId')??'');setFrom(q.get('from')??'');setTo(q.get('to')??'');
    };
    return subscribeLocationChange(restore);
  },[props.active,props.embedded,props.route]);
  useEffect(()=>{if(!props.embedded||props.active===false)return;const query=currentQuery();for(const [key,value]of Object.entries({recordType:props.route==='history'?tab:'',group:props.route==='usage'?group:'',search,providerId,deploymentId,status,from,to})){if(value)query.set(key,value);else query.delete(key);}const href=(props.route==='history'?'/observability/history':'/observability/usage')+(query.size?'?'+query:'');if(currentFullPath()!==href)commitStudioLocation(href,true);},[props.active,props.embedded,props.route,tab,group,search,providerId,deploymentId,status,from,to]);
  const params=new URLSearchParams();if(providerId)params.set('providerId',providerId);if(deploymentId)params.set('deploymentId',deploymentId);if(from)params.set('from',new Date(`${from}T00:00:00`).toISOString());if(to)params.set('to',new Date(`${to}T23:59:59.999`).toISOString());
  const query=params.toString();
  const conversations=useQuery({queryKey:['conversations'],queryFn:()=>api<Conversation[]>('/conversations'),enabled:props.active!==false&&props.route==='history'&&tab==='conversations'});
  const experiments=useQuery({queryKey:['experiments'],queryFn:()=>api<Experiment[]>('/experiments'),enabled:props.active!==false&&props.route==='history'&&tab==='experiments'});
  const usage=useQuery({queryKey:['usage',query],queryFn:()=>api<UsageReport>(`/usage?${query}`),enabled:props.active!==false&&(props.route==='usage'||tab==='requests')});
  const inspect=async(id:string,attemptId:string)=>{setBusy(id);try{const detail=await api<RunView>(`/runs/${id}`);if(props.embedded)setInspected(detail);else props.onInspect(detail,attemptId);}catch(error){props.notify(errorText(error));}finally{setBusy('');}};
  const records=usage.data?.records.filter(record=>(!status||record.status===status)&&`${record.model} ${record.id} ${statusLabels[record.status]}`.toLowerCase().includes(search.toLowerCase()))??[];
  const groups=[...new Set(records.map(record=>group==='operation'?record.operation:record.model))].map(key=>({key,rows:records.filter(record=>(group==='operation'?record.operation:record.model)===key)}));
  const activeError=props.route==='usage'||tab==='requests'?usage.error:tab==='experiments'?experiments.error:conversations.error;
  const summary=usage.data?.summary;
  useEffect(()=>{if(!props.refreshSignal||props.active===false)return;if(props.route==='usage'||tab==='requests')void usage.refetch();else if(tab==='experiments')void experiments.refetch();else void conversations.refetch();},[props.refreshSignal]);
  const matchingConversations = conversations.data?.filter(conversation => conversation.title.includes(search));
  const matchingExperiments = experiments.data?.filter(experiment => experiment.name.includes(search));
  const dates=<div className="topbar-date-range"><Input aria-label="开始日期" type="date" value={from} onChange={event=>setFrom(event.target.value)}/><span>至</span><Input aria-label="结束日期" type="date" value={to} min={from} onChange={event=>setTo(event.target.value)}/></div>;
  const historyControls=<>{props.embedded?<Select aria-label="模型记录类型" value={tab} onValueChange={value=>setTab(value as typeof tab)}><option value="conversations">对话记录</option><option value="experiments">实验快照</option><option value="requests">请求日志</option></Select>:<div className="tabs">{([{id:'conversations',label:'对话记录'},{id:'experiments',label:'实验快照'},{id:'requests',label:'请求日志'}] as const).map(item=><button key={item.id} className={tab===item.id?'active':''} onClick={()=>{setTab(item.id);setSearch('');setStatus('');}}>{item.label}</button>)}</div>}{tab==='requests'&&<Select aria-label="状态筛选" value={status} onChange={event=>setStatus(event.target.value)}><option value="">全部状态</option>{Object.entries(statusLabels).map(([value,label])=><option key={value} value={value}>{label}</option>)}</Select>}{dates}<label className={props.embedded ? "studio-search-field records-search" : "search-field records-search"}><Search aria-hidden="true"/><Input type="search" aria-label="搜索记录" value={search} onChange={event=>setSearch(event.target.value)} placeholder="搜索记录…"/></label>
    <Button className="obs-attachments" onClick={() => setLibraryOpen(true)}><Paperclip aria-hidden="true" />我的附件</Button>
  </>;
  const usageControls=<>{props.embedded?<Select aria-label="模型统计分组" value={group} onValueChange={value=>setGroup(value as typeof group)}><option value="model">按模型</option><option value="operation">按模态</option><option value="records">请求明细</option></Select>:<div className="tabs records-group-tabs">{([{id:'model',label:'按模型'},{id:'operation',label:'按模态'},{id:'records',label:'请求明细'}] as const).map(item=><button key={item.id} className={group===item.id?'active':''} onClick={()=>setGroup(item.id)}>{item.label}</button>)}</div>}{dates}<Select aria-label="模型筛选" value={deploymentId} onChange={event=>setDeploymentId(event.target.value)}><option value="">全部模型</option>{props.deployments.map(deployment=><option value={deployment.id} key={deployment.id}>{deployment.name}</option>)}</Select></>;
  const requestTable=<div className="table-wrap studio-table-scroll"><table className="studio-table"><thead><tr><th>运行 / 尝试</th><th>模型 / 操作</th><th>状态</th><th>输入</th><th>输出</th><th>总 Token</th><th>耗时</th><th>时间</th><th>操作</th></tr></thead><tbody>{records.map(record=><tr key={record.attemptId}><td className="mono">{record.id.slice(0,8)}<small>{record.attemptId.slice(0,8)}</small></td><td>{record.model}<small>{operationLabels[record.operation]}</small></td><td>{statusLabels[record.status]}</td><td>{formatUsage(record.usage?.inputTokens)}</td><td>{formatUsage(record.usage?.outputTokens)}</td><td>{formatUsage(record.usage?.totalTokens)}{record.usage?.totalSource==='derived'?'（推导）':''}</td><td>{record.latencyMs==null?'未提供':`${record.latencyMs} ms`}</td><td>{formatDate(record.createdAt)}</td><td><Button variant="ghost" disabled={busy===record.id} onClick={()=>void inspect(record.id,record.attemptId)}>查看调试</Button></td></tr>)}</tbody></table>{!records.length&&usage.isSuccess&&!usage.isFetching&&<Empty title="暂无运行记录">完成一次模型调用后，记录会显示在这里。</Empty>}</div>;
  return <section className={`records-shell${props.embedded?' records-shell--embedded':''}`}>{!props.embedded&&<WorkbenchTopbar {...props.topbar} modes={<span className="topbar-mode-label">{props.route==='history'?'历史记录':'统计'}</span>}>{props.route==='usage'&&<a className="btn" href={`/api/usage/export?${query}`} download="studio-usage.csv"><Download/>导出</a>}<RefreshButton aria-label="刷新记录" onRefresh={()=>props.route==='usage'||tab==='requests'?usage.refetch():tab==='experiments'?experiments.refetch():conversations.refetch()}/></WorkbenchTopbar>}{props.embedded&&props.toolbarHost&&props.active!==false?createPortal(props.route==='history'?historyControls:usageControls,props.toolbarHost):null}<section className="page records-page">{(!props.embedded||!props.toolbarHost)&&<div className="content-filterbar">{props.route==='history'?historyControls:usageControls}</div>}

    {props.route === 'history' && props.active !== false && libraryOpen &&
      <AssetLibrary deployments={props.deployments} onClose={() => setLibraryOpen(false)}/>}
    <ErrorMessage message={activeError?errorText(activeError):undefined}/>
    {(props.route === 'usage' || tab === 'requests') && usage.isPending &&
      <p className="hint" role="status">正在读取模型用量…</p>}
    {props.route==='usage' && summary && <>
      <section className="obs-metrics" aria-label="模型用量概览">
        <Metric label="输入 Token" value={formatUsage(summary.inputTokens)}>
          未提供 {summary.missingByField.inputTokens ?? '—'} 次
        </Metric>
        <Metric label="输出 Token" value={formatUsage(summary.outputTokens)}>
          未提供 {summary.missingByField.outputTokens ?? '—'} 次
        </Metric>
        <Metric label="总 Token" value={formatUsage(summary.totalTokens)}>
          总量未知 {summary.unknown ?? '—'} 次
        </Metric>
        <Metric label="请求尝试数" value={summary.requests}>
          <span>完成 {summary.successes ?? '—'} 次</span>
          <span>成功率 {summary.requests > 0 ? (summary.successes / summary.requests * 100).toFixed(1) + '%' : '未提供'}</span>
        </Metric>
      </section>
      <p className="hint section-note">汇总当前筛选下最近最多 {usage.data?.limit??10000} 条 Attempt；重试作为独立尝试保留。缺失字段不填零，已知值汇总不表示完整消耗。</p><div className="usage-units"><span>缓存输入子集：{formatUsage(summary.cacheTokens)}</span><span>图片：{formatUsage(summary.images)} 张</span><span>音频：{formatUsage(summary.audioSeconds)} 秒</span><span>视频：{formatUsage(summary.videoSeconds)} 秒</span></div>
    {usage.data&&usage.data.series.length>0&&<section className="usage-chart"><h2>每日已报告 Token</h2><div className="chart-bars">{usage.data.series.slice().reverse().slice(-14).map(day=>{const max=usage.data!.series.reduce((value,current)=>BigInt(current.totalTokens??'0')>value?BigInt(current.totalTokens??'0'):value,1n);const height=Number(BigInt(day.totalTokens??'0')*100n/max);return <div className="chart-column" key={day.day}><span className="hint">{formatUsage(day.totalTokens)}</span><svg viewBox="0 0 48 108" role="img" aria-label={`${day.day} Token ${formatUsage(day.totalTokens)}`}><rect x="5" y={108-height} width="38" height={height} rx="2"/></svg><span className="hint">{day.day.slice(5)}</span></div>;})}</div></section>}
    </>}
    {props.route==='history'&&tab==='conversations'&&<>{conversations.isFetching&&<p className="hint">正在加载对话…</p>}<div className="history-list">{matchingConversations?.map(conversation=><div className="history-row" key={conversation.id}><div><h2>{conversation.title}</h2><p className="hint">{formatDate(conversation.createdAt)} · {conversation.id.slice(0,8)}</p></div><Button disabled={busy===conversation.id} onClick={async()=>{setBusy(conversation.id);try{const result=await api<{runs:RunView[]}>(`/conversations/${conversation.id}`);props.onRestore(conversation.id,result.runs);}catch(error){props.notify(errorText(error));}finally{setBusy('');}}}>继续对话</Button></div>)}</div>{conversations.isSuccess && !matchingConversations?.length && !conversations.isFetching && (search ?
      <div className="studio-empty-inline"><h2>没有匹配的对话</h2><Button onClick={() => setSearch('')}>清除筛选</Button></div> :
      <Empty title="还没有对话记录">在对话页发送第一条消息后自动保存。</Empty>)}</>}
    {props.route==='history'&&tab==='experiments'&&<>{experiments.isFetching&&<p className="hint">正在加载实验…</p>}<div className="history-list">{matchingExperiments?.map(experiment=><div className="history-row" key={experiment.id}><div><h2>{experiment.name}</h2><p className="hint">{operationLabels[experiment.snapshot.operation]} · {experiment.snapshot.variants.length} 个模型 · {formatDate(experiment.createdAt)}</p><p className="history-preview">{experiment.snapshot.input}</p></div><div className="row-actions"><Button variant="ghost" onClick={()=>downloadJson(`实验-${experiment.id}.json`,experiment)}><Download/>导出</Button><Button disabled={!ENABLE_VECTOR&&isVectorOperation(experiment.snapshot.operation)} aria-label={!ENABLE_VECTOR&&isVectorOperation(experiment.snapshot.operation)?'当前版本暂未开放向量实验':'重放快照'} onClick={()=>props.onReplay({...experiment.snapshot,experimentId:experiment.id})}>{!ENABLE_VECTOR&&isVectorOperation(experiment.snapshot.operation)?'向量实验暂未开放':'重放快照'}</Button></div></div>)}</div>{experiments.isSuccess && !matchingExperiments?.length && !experiments.isFetching && (search ?
      <div className="studio-empty-inline"><h2>没有匹配的实验</h2><Button onClick={() => setSearch('')}>清除筛选</Button></div> :
      <Empty title="还没有保存的实验">在操场运行后点击“保存实验”，保留可重现的输入与配置。</Empty>)}</>}
    {(props.route==='history'&&tab==='requests')||(props.route==='usage'&&group==='records')?requestTable:props.route==='usage'?<div className="table-wrap studio-table-scroll"><table className="studio-table"><thead><tr><th>{group==='operation'?'模态':'模型'}</th><th>请求尝试数</th><th>输入 Token</th><th>输出 Token</th><th>总 Token</th><th>图片张数</th></tr></thead><tbody>{groups.map(item=><tr key={item.key}><td>{group==='operation'?operationLabels[item.key as keyof typeof operationLabels]:item.key}</td><td>{item.rows.length}</td><td>{formatUsage(total(item.rows,'inputTokens'))}</td><td>{formatUsage(total(item.rows,'outputTokens'))}</td><td>{formatUsage(total(item.rows,'totalTokens'))}</td><td>{formatUsage(total(item.rows,'images'))}</td></tr>)}</tbody></table>{!groups.length&&usage.isSuccess&&!usage.isFetching&&<Empty title="暂无用量数据">数据以厂商返回的原始 usage 为准。</Empty>}</div>:null}
    {(props.route==='usage'||tab==='requests')&&<p className="hint section-note">跨模型 Token 仅作工作量参考；缓存等子集不再次加到总量。导出保留每次尝试及原始 usage。</p>}
  </section>{inspected&&<aside className="ob-model-inspector" aria-label="模型运行详情"><header><strong>模型运行详情</strong><Button onClick={()=>setInspected(null)}>关闭详情</Button></header><pre>{JSON.stringify(inspected,null,2)}</pre></aside>}</section>;
}
