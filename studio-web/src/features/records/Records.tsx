import { DirectoryPagination } from '@/shared/ui/DirectoryPagination';
import { readDirectoryPage } from '@/shared/lib/pagination';
import { validDay } from '@/shared/ui/DateRangePicker';
import { workbenchScope } from '@/shared/api/workbenchServices';
import { conversationPage } from './conversationPage';
import { AssetLibrary } from '@/features/assets/AssetLibrary';
import { useEffect, useState, useSyncExternalStore, useCallback, type ReactNode } from 'react';
import { createPortal } from 'react-dom';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Download, Paperclip, Search } from 'lucide-react';
import { Button, DateRangePicker, Empty, Input, PageLoading, Select, StudioQueryError } from '@/shared/ui';
import { type RunView, type Submit } from '@agent-studio/contracts/legacy/index';
import { api, errorText, formatDate, formatUsage, type Credential, type Deployment, type Provider, type UsageRecord, type UsageReport } from '@/shared/api/client';
import {commitStudioLocation,currentFullPath,currentSearchParams,subscribeLocationChange} from '@/router';
import { Metric } from './ObservationMetrics';
import { WorkbenchTopbar, type WorkbenchTopbarProps } from '@/layout/WorkbenchTopbar';

type Props={embedded?:boolean;active?:boolean;toolbarHost?:HTMLElement|null;topbar:WorkbenchTopbarProps;route:'history'|'usage';providers?:Provider[];credentials?:Credential[];deployments:Deployment[];deploymentError?:ReactNode;notify:(message:string)=>void;onRestore:(id:string,runs:RunView[])=>void;onReplay:(snapshot:Submit)=>void;onInspect:(run:RunView,attemptId?:string)=>void};
function total(records:UsageRecord[],key:'inputTokens'|'outputTokens'|'totalTokens'|'images'){const known=records.flatMap(record=>record.usage?.[key]!=null?[record.usage[key]!]:[]);return known.length?known.reduce((sum,value)=>sum+BigInt(value),0n).toString():null;}
export function Records(props:Props){
  const [libraryOpen, setLibraryOpen] = useState(false);
  useEffect(() => {
    if (props.active === false || props.route !== 'history') setLibraryOpen(false);
  }, [props.active, props.route]);
  const isHistory = props.route === 'history';
  const current = useSyncExternalStore(subscribeLocationChange, currentFullPath, () => '');
  const filters = new URLSearchParams(current.split('?')[1]);
  const {page,pageSize} = readDirectoryPage(filters);
  const search = filters.get('search')?.slice(0,200) ?? '';
  const deploymentId = filters.get('deploymentId') ?? '';
  const day = (key:string) => {
    const value = filters.get(key) ?? '';
    return validDay(value) ? value : '';
  };
  const from = day('from'), to = day('to');
  const invalidRange = !!(from && to && from > to);
  const [busy,setBusy] = useState('');
  const [input,setInput] = useState(search);
  const scope = workbenchScope(useQueryClient());
  const route = isHistory ? '/observability/history' : '/observability/usage';
  const change = useCallback((values:Record<string,string>)=>{
    const next = currentSearchParams();
    for (const key of ['recordType','group','providerId','status']) next.delete(key);
    for (const [key,value] of Object.entries(values)) {
      if (value) next.set(key,value);
      else next.delete(key);
    }
    commitStudioLocation(route + (next.size ? '?' + next : ''),true);
  },[route]);
  useEffect(()=>{ setInput(search); },[search,props.active]);
  useEffect(()=>{
    if (!isHistory || props.active === false || input.trim() === search) return;
    const timer = window.setTimeout(()=>change({search:input.trim(),page:''}),250);
    return ()=>window.clearTimeout(timer);
  },[isHistory,props.active,search,input,change]);
  const params = new URLSearchParams();
  if (from) params.set('from',new Date(from+'T00:00:00').toISOString());
  if (to) params.set('to',new Date(to+'T23:59:59.999').toISOString());
  if (isHistory) {
    params.set('page',String(page));
    params.set('pageSize',String(pageSize));
    if (search) params.set('search',search);
  } else if (deploymentId) params.set('deploymentId',deploymentId);
  const query = params.toString();
  const enabled = props.active !== false && !invalidRange;
  const conversations = useQuery({
    queryKey:['conversations',...scope,query], queryFn:({signal})=>conversationPage(params, signal),
    enabled:enabled && isHistory, gcTime:0,
  });
  const usage = useQuery({
    queryKey:['usage',...scope,query],queryFn:({signal})=>api<UsageReport>('/usage?'+query,{signal}),
    enabled:enabled && !isHistory,
  });
  const directory = conversations.isSuccess ? conversations.data : undefined;
  const lastPage = directory && Math.max(1,Math.ceil(directory.total/pageSize));
  useEffect(()=>{
    if (enabled && isHistory && lastPage && page>lastPage) change({page:String(lastPage)});
  },[enabled,isHistory,page,lastPage,change]);
  const activeQuery = isHistory ? conversations : usage;
  const summary = usage.data?.summary;
  const byModel = new Map<string,UsageRecord[]>();
  for (const row of usage.data?.records ?? []) {
    const rows = byModel.get(row.model) ?? [];
    rows.push(row);
    byModel.set(row.model,rows);
  }
  const dates = <DateRangePicker start={from} end={to} invalid={invalidRange}
    onChange={({start,end})=>change({from:start,to:end,page:''})}/>;
  const restore = async (id:string) => {
    setBusy(id);
    try {
      const result = await api<{runs:RunView[]}>('/conversations/'+encodeURIComponent(id));
      props.onRestore(id,result.runs);
    } catch (error) {
      props.notify(errorText(error));
    } finally {
      setBusy('');
    }
  };
  const historyControls = <>
    <label className={props.embedded ? 'studio-search-field records-search' : 'search-field records-search'}>
      <Search aria-hidden="true"/>
      <Input type="search" aria-label="搜索记录" value={input} maxLength={200}
        onChange={event=>setInput(event.target.value)} placeholder="搜索对话标题或 ID"
        onKeyDown={event=>{if (event.key==='Enter' && !event.nativeEvent.isComposing) change({search:input.trim(),page:''});}}/>
    </label>
    {dates}
    <Button className="obs-attachments" onClick={() => setLibraryOpen(true)}><Paperclip aria-hidden="true" />我的附件</Button>
  </>;
  const usageControls = <>
    {props.deploymentError ? !activeQuery.isError && props.deploymentError :
      <Select className="records-model-filter" aria-label="模型筛选" value={deploymentId} onValueChange={value=>change({deploymentId:value})}>
        <option value="">全部模型</option>
        {props.deployments.map(deployment=><option value={deployment.id} key={deployment.id}>{deployment.name}</option>)}
      </Select>}
    {dates}
  </>;
  return <section className={`records-shell${props.embedded?' records-shell--embedded':''}`}>{!props.embedded&&<WorkbenchTopbar {...props.topbar} modes={<span className="topbar-mode-label">{props.route==='history'?'历史记录':'统计'}</span>}>{props.route==='usage'&&<a className="btn" href={`/api/usage/export?${query}`} download="studio-usage.csv"><Download/>导出</a>}</WorkbenchTopbar>}{props.embedded&&props.toolbarHost&&props.active!==false?createPortal(props.route==='history'?historyControls:usageControls,props.toolbarHost):null}<section className="page records-page">{(!props.embedded||!props.toolbarHost)&&<div className="content-filterbar">{props.route==='history'?historyControls:usageControls}</div>}

    {props.route === 'history' && props.active !== false && libraryOpen &&
      <AssetLibrary deployments={props.deployments} onClose={() => setLibraryOpen(false)}/>}
    {invalidRange ? <p className="hint" role="alert">开始日期不能晚于结束日期</p> : activeQuery.isError ? (
      <StudioQueryError error={activeQuery.error} busy={activeQuery.isFetching} retry={() => activeQuery.refetch()}/>
    ) : !isHistory && usage.isPending ? (
      <p className="hint" role="status">正在读取模型用量…</p>
    ) : <>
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
      <p className="hint section-note">最近 {usage.data?.limit??10000} 次请求尝试，仅汇总已报告用量。</p><div className="usage-units"><span>缓存输入子集：{formatUsage(summary.cacheTokens)}</span><span>图片：{formatUsage(summary.images)} 张</span><span>音频：{formatUsage(summary.audioSeconds)} 秒</span><span>视频：{formatUsage(summary.videoSeconds)} 秒</span></div>
    {usage.data&&usage.data.series.length>0&&<section className="usage-chart"><h2>每日已报告 Token</h2><div className="chart-bars">{usage.data.series.slice().reverse().slice(-14).map(day=>{const max=usage.data!.series.reduce((value,current)=>BigInt(current.totalTokens??'0')>value?BigInt(current.totalTokens??'0'):value,1n);const height=Number(BigInt(day.totalTokens??'0')*100n/max);return <div className="chart-column" key={day.day}><span className="hint">{formatUsage(day.totalTokens)}</span><svg viewBox="0 0 48 108" role="img" aria-label={`${day.day} Token ${formatUsage(day.totalTokens)}`}><rect x="5" y={108-height} width="38" height={height} rx="2"/></svg><span className="hint">{day.day.slice(5)}</span></div>;})}</div></section>}
    </>}
    {isHistory ? <>
      {conversations.isPending && <PageLoading label="正在读取对话…"/>}
      {directory && <>
        <div className="history-list" key={query}>
          {directory.items.map(conversation=><div className="history-row" key={conversation.id}>
            <div><h2>{conversation.title}</h2>
              <p className="hint">{formatDate(conversation.createdAt)} · {conversation.id.slice(0,8)}</p>
            </div>
            <Button disabled={!!busy} onClick={()=>void restore(conversation.id)}>继续对话</Button>
          </div>)}
        </div>
        {directory.total === 0 && (search || from || to ?
          <div className="studio-empty-inline"><h2>没有匹配的对话</h2>
            <Button onClick={()=>{setInput(''); change({search:'',from:'',to:'',page:''});}}>清除筛选</Button>
          </div> : <Empty title="还没有对话记录">在对话页发送第一条消息后自动保存。</Empty>)}
        <DirectoryPagination label="对话记录" page={page} pageSize={pageSize} total={directory.total}
          loading={conversations.isFetching} onPage={value=>change({page:String(value)})}
          onPageSize={size=>change({page:'',pageSize:String(size)})}/>
      </>}
    </> : <div className="table-wrap studio-table-scroll">
      <table className="studio-table">
        <thead><tr><th>模型</th><th>请求尝试数</th><th>输入 Token</th><th>输出 Token</th><th>总 Token</th><th>图片张数</th></tr></thead>
        <tbody>{[...byModel].map(([model,rows])=><tr key={model}>
          <td>{model}</td><td>{rows.length}</td>
          <td>{formatUsage(total(rows,'inputTokens'))}</td><td>{formatUsage(total(rows,'outputTokens'))}</td>
          <td>{formatUsage(total(rows,'totalTokens'))}</td><td>{formatUsage(total(rows,'images'))}</td>
        </tr>)}</tbody>
      </table>
      {!byModel.size && usage.isSuccess && !usage.isFetching && <Empty title="暂无用量数据">数据以厂商返回的原始 usage 为准。</Empty>}
    </div>}
    </>}
  </section></section>;
}
