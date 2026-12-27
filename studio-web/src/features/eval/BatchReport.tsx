import { useQueries, useQuery, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { Select, StudioQueryError } from '@/shared/ui';
import { serviceId, evalFetch, workbenchScope } from '@/shared/api/workbenchServices';
import type { ExperimentRecord, EvalSuiteRecord } from '@/features/agents/eval/client';
import { ExperimentReport } from './ExperimentReport';

function partQuery(scope:ReturnType<typeof workbenchScope>,report?:ExperimentRecord,index=0) {
  const part = report?.parts?.[index];
  return {
    queryKey:['studio-eval-part',...scope,report?.id,part?.id],
    enabled:!!part, retry:false,
    queryFn:async()=>{
      const data = await evalFetch<ExperimentRecord>('/v1/experiments/'+serviceId(part!.id));
      if (data.id!==part?.id || data.application_id!==report?.application_id ||
          data.suite_id!==report?.suite_id || data.suite_version_id!==report?.suite_version_id)
        throw new Error('报告与当前评测集版本不匹配。');
      return data;
    },
  };
}

// 先在整套用例中搜索，再按当前页的原始序号加载所需报告，避免把批次当作搜索边界。
export function useVisibleParts(report:ExperimentRecord|undefined,suite:EvalSuiteRecord,ids:Set<string>) {
  const scope = workbenchScope(useQueryClient());
  const queries = report?.parts?.flatMap((part,index)=>{
    for(let i=part.offset;i<part.offset+part.count;i++) {
      if(ids.has(suite.cases[i]?.id)) return [partQuery(scope,report,index)];
    }
    return [];
  }) ?? [];
  return useQueries({queries});
}

export function BatchPicker({report,index,onChange}:{
  report:ExperimentRecord;index:number;onChange:(index:number)=>void;
}) {
  if (!report.parts?.length) return null;
  return <Select aria-label="报告分批" value={String(index)} onValueChange={v=>onChange(Number(v))}>
    {report.parts.map((p,i)=><option key={p.id} value={String(i)}>第 {p.offset+1}–{p.offset+p.count} 条 · 通过 {p.passed} 条</option>)}
  </Select>;
}

export function BatchReport({report,...props}:{report:ExperimentRecord;suite?:EvalSuiteRecord;onHref:(href:string)=>void;onRun?:(id:string,session?:string)=>void}) {
  const [index,setIndex] = useState(0);
  const part = useQuery(partQuery(workbenchScope(useQueryClient()),report,index));
  if(!report.parts?.length) return <ExperimentReport {...props} experiment={report}/>;
  return <>
    <div className="evalc-row"><strong>整批 {report.summary.total_cases} 条 · 通过率 {Math.round(report.summary.candidate_pass_rate*100)}%</strong>
      <BatchPicker report={report} index={index} onChange={setIndex}/></div>
    {part.isError ? <StudioQueryError error={part.error} retry={()=>part.refetch()} busy={part.isFetching}/> :
      part.data ? <ExperimentReport key={part.data.id} {...props} experiment={part.data}/> : <p>正在读取本批评测结果…</p>}
  </>;
}
