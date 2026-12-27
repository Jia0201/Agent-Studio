import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Play } from 'lucide-react';
import { evalFetch, serviceId, workbenchScope } from '@/shared/api/workbenchServices';
import { errorText, formatDate } from '@/shared/api/client';
import { clientUuid } from '@/shared/lib/uuid';
import { Button, Select, StudioQueryError } from '@/shared/ui';

type Kind = 'skill'|'knowledge';
type Evidence = {case_id:string; passed:boolean; rank?:number; document_id?:string; needs_review?:boolean; operation_id?:string; output?:string};
type Report = {id:string; kind:Kind; suite_id:string; revision:number; created_at:string;
  summary:{total_cases:number;candidate_passed_cases:number};results:Evidence[]};
type Job = {request_id:string;status:'running'|'unknown'|'completed'|'failed';experiment?:Report;completed_cases?:number;total_cases?:number};

export function useChecks(kind:Kind,suite:{id:string;revision:number},count:number,enabled=true) {
  const client=useQueryClient();
  const scope=workbenchScope(client);
  const [selected,setSelected]=useState('');
  const [confirm,setConfirm]=useState(false);
  const [busy,setBusy]=useState(false);
  const [error,setError]=useState('');
  const key=['studio-eval-checks',...scope,kind,suite.id];
  const jobKey=[...key,suite.revision,'job'];
  const matches=(report:Report)=>report.suite_id===suite.id && report.kind===kind && report.revision===suite.revision;
  const history=useQuery({queryKey:key,retry:false,enabled,
    queryFn:()=>evalFetch<{items:Report[]}>('/v1/checks/reports?suite_id='+serviceId(suite.id))});
  const reports=history.isSuccess ? history.data.items.filter(matches) : [];
  const report=reports.find(r=>r.id===selected) ?? reports[0];
  const results=new Map(report?.results.map(row=>[row.case_id,row]));
  function accept(result:Job,id:string):Job {
    if(result.request_id!==id || !['completed','failed','running','unknown'].includes(result.status))
      return {status:'unknown',request_id:id};
    if(result.status!=='completed') return result;
    const record=result.experiment;
    if(!record || !matches(record)) return {status:'unknown',request_id:id};
    client.setQueryData<{items:Report[]}>(key,prev=>({items:[record,...(prev?.items??[]).filter(item=>item.id!==record.id)]}));
    setSelected(record.id);
    return {status:'completed',request_id:id};
  }
  const job=useQuery<Job|null>({
    queryKey:jobKey,initialData:null,gcTime:Infinity,retry:false,refetchOnWindowFocus:false,
    enabled:q=>q.state.data?.status==='running',
    refetchInterval:q=>q.state.data?.status==='running' && !q.state.error ? 2500 : false,
    queryFn:async()=>{
      const current=client.getQueryData<Job>(jobKey);
      if(!current || current.status==='completed'||current.status==='failed') return current??null;
      return accept(await evalFetch<Job>('/v1/jobs/'+serviceId(current.request_id)),current.request_id);
    },
  });
  const pending=job.data?.status==='running' || job.data?.status==='unknown';
  async function run() {
    if(!confirm || busy || pending || !enabled || !count) return;
    const id=clientUuid();
    setConfirm(false);setBusy(true);setError('');
    client.setQueryData(jobKey,{request_id:id,status:'unknown'});
    try {
      const result=await evalFetch<Job>('/v1/checks/jobs',{method:'POST',key:id,
        body:JSON.stringify({kind,suite_id:suite.id,revision:suite.revision,confirmed_run_count:count})});
      client.setQueryData(jobKey,accept(result,id));
    } catch(cause) {
      if((cause as {code?:string}).code!=='EVALUATION_RESULT_UNKNOWN') {
        client.setQueryData(jobKey,null);setError(errorText(cause));
      }
    } finally {setBusy(false);}
  }
  const controls=enabled && <div className="evalc-row">
    {report && <Select aria-label="执行记录" value={report.id} onValueChange={setSelected}>
      {reports.map(r=><option key={r.id} value={r.id}>{formatDate(r.created_at)} · 通过 {r.summary.candidate_passed_cases}/{r.summary.total_cases}</option>)}
    </Select>}
    {history.isError && <StudioQueryError error={history.error} busy={history.isFetching} retry={()=>history.refetch()}/>}
    {error && <span role="alert">{error}</span>}
    {job.data?.status==='failed' && <span role="alert">执行失败，请检查权限、版本和输入。</span>}
    {pending ? <><span role="status">{job.isError || job.data?.status==='unknown'?'状态待核对':'已完成 '+(job.data?.completed_cases??0)+' / '+count}</span>
      <Button disabled={busy||job.isFetching} onClick={()=>void job.refetch()}>核对状态</Button></> :
    confirm ? <><Button onClick={()=>setConfirm(false)}>取消</Button>
      <Button variant="default" onClick={()=>void run()}>确认执行 {count} 条</Button></> :
    <Button disabled={busy||!count} variant="default" onClick={()=>setConfirm(true)}><Play/>{kind==='skill'?'运行沙箱脚本':'运行检索评测'}</Button>}
  </div>;
  return {results,controls};
}
