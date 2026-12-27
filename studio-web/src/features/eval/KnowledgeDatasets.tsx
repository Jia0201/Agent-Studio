import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { ArrowLeft, Plus, Trash2 } from 'lucide-react';
import { Button, Input, PageLoading, Select, StudioQueryError } from '@/shared/ui';
import { errorText, formatDate } from '@/shared/api/client';
import { evalFetch, workbenchScope } from '@/shared/api/workbenchServices';
import { clientUuid } from '@/shared/lib/uuid';
import { useCatalog, type Base } from '@/features/knowledge/api';
import type { EvalSuiteRecord } from '@/features/agents/eval/client';
import { useEditorGuard } from '@/features/studio/useNavigationGuard';
import { PasteCases, useCasePage } from './CaseRows';
import { EvaluationTable } from './EvaluationTable';
import type { Destination, Navigate } from './useEvaluationDirectory';
import { useChecks } from './ResourceChecks';

const mode='knowledge-sets';
export function KnowledgeDatasets({navigate,route}:{navigate:Navigate;route:Destination}) {
  const client=useQueryClient();
  const key=['studio-knowledge-eval-suites',...workbenchScope(client)];
  const catalog=useCatalog();
  const suites=useQuery({queryKey:key,retry:false,queryFn:()=>evalFetch<{items:EvalSuiteRecord[]}>('/v1/knowledge/suites')});
  const [filter,setFilter]=useState('');
  const bases=catalog.data?.items??[];
  const owner=(s:EvalSuiteRecord)=>bases.find(b=>s.application_id==='knowledge:'+b.id);
  const rows=suites.data?.items??[];
  const selected=rows.find(s=>s.id===route.suite);
  const back=()=>navigate({mode});
  if(catalog.isError||suites.isError) return <StudioQueryError error={catalog.error??suites.error}
    retry={()=>Promise.all([catalog.refetch(),suites.refetch()])} busy={catalog.isFetching||suites.isFetching}/>;
  if(catalog.isPending||suites.isPending) return <PageLoading label="正在读取知识库…"/>;
  if(route.action==='new') return <CreateDataset bases={bases} initial={route.agent} back={back} saved={record=>{
    client.setQueryData<{items:EvalSuiteRecord[]}>(key,prev=>({items:[record,...(prev?.items??[]).filter(s=>s.id!==record.id)]}));
    void client.invalidateQueries({queryKey:key});
    navigate({mode,suite:record.id},true);
  }}/>;
  if(route.suite) return selected && owner(selected) ?
    <Detail key={selected.version_id} suite={selected} name={owner(selected)!.name} back={back}/> :
    <div className="ev-blank">评测集或知识库不可用。<Button onClick={back}>返回列表</Button></div>;
  return <EvaluationTable label="知识库评测集" rows={rows.filter(s=>owner(s) && (!filter||owner(s)?.id===filter))}
    identify={s=>s.id} match={s=>s.name+' '+owner(s)?.name} tools={<>
      <Select aria-label="知识库" value={filter} onValueChange={setFilter}><option value="">全部知识库</option>
        {bases.map(b=><option key={b.id} value={b.id}>{b.name}</option>)}</Select>
      <span className="evalc-spacer"/>
      <Button variant="default" disabled={!bases.length} onClick={()=>navigate({mode,action:'new',agent:filter})}><Plus/>新建知识库评测集</Button>
    </>} empty={bases.length?'暂无知识库评测集':'当前空间暂无可用知识库'} fields={[
      ['评测集名称',s=><button className="ev-link" onClick={()=>navigate({mode,suite:s.id})}>{s.name}</button>],
      ['所属知识库',s=>owner(s)?.name],['问题数',s=>s.cases.length],['更新时间',s=>formatDate(s.updated_at)],
      ['操作',s=><Button size="sm" onClick={()=>navigate({mode,suite:s.id})}>查看与评测</Button>],
    ]}/>;
}
function Detail({suite,name,back}:{suite:EvalSuiteRecord;name:string;back:()=>void}) {
  const {controls,results}=useChecks('knowledge',suite,suite.cases.length);
  return <div className="ev-sheet">
    <div className="evalc-row"><Button variant="ghost" onClick={back}><ArrowLeft/>知识库评测集</Button>
      <h2>{suite.name}</h2><span>{name}</span><span className="evalc-spacer"/>{controls}</div>
    <EvaluationTable label="检索用例" rows={suite.cases} identify={c=>c.id} match={c=>c.input+' '+c.expected_text} fields={[
      ['原始 Query',c=>c.input],['预期片段或文档名',c=>c.expected_text],
      ['检索结果',c=>results.has(c.id)?results.get(c.id)?.passed?'命中':'未命中':null],
      ['命中排名',c=>results.get(c.id)?.rank||null],['文档 ID',c=>results.get(c.id)?.document_id],
    ]}/>
  </div>;
}

function CreateDataset({bases,initial,back,saved}:{bases:Base[];initial?:string;back:()=>void;saved:(s:EvalSuiteRecord)=>void}) {
  const [base,setBase]=useState(initial||bases[0]?.id||'');
  const [name,setName]=useState('');
  const [rows,setRows]=useState([['','']]);
  const [busy,setBusy]=useState(false);
  const [error,setError]=useState('');
  const [key,setKey]=useState(clientUuid);
  const page=useCasePage(rows.length,'检索用例');
  const {guard,requestLeave}=useEditorGuard(!!name||rows.some(row=>row.some(Boolean)));
  function change(list:string[][]){setKey(clientUuid());setRows(list);setError('');}
  async function save() {
    const bad=rows.findIndex(([q,t])=>!q?.trim()||!t?.trim()||q.length>500||t.length>4000);
    if(bad>=0) {page.show(bad);return setError('请检查第 '+(bad+1)+' 条。问题和预期内容必填，分别最多 500 和 4000 字。');}
    setBusy(true);setError('');
    try {
      saved(await evalFetch<EvalSuiteRecord>('/v1/knowledge/suites',{method:'POST',key,
        body:JSON.stringify({name:name.trim(),base_id:base,cases:rows.map(([q,t])=>({input:q.trim(),expected_text:t.trim()}))})}));
    } catch(cause){setError(errorText(cause));} finally{setBusy(false);}
  }
  return <><main className="evalc-workpage">
    <header className="evalc-row"><Button disabled={busy} onClick={()=>requestLeave(back)}><ArrowLeft/>返回</Button><h1>新建知识库评测集</h1></header>
    <div className="evalc-dialog__scroll">
      <div className="evalc-row"><Select disabled={busy} aria-label="目标知识库" value={base} onValueChange={id=>{setKey(clientUuid());setBase(id);}}>
        {bases.map(b=><option key={b.id} value={b.id}>{b.name}</option>)}</Select>
        <Input disabled={busy} aria-label="评测集名称" placeholder="评测集名称" maxLength={120} value={name}
          onChange={e=>{setKey(clientUuid());setName(e.target.value);}}/></div>
      <PasteCases maxColumns={2} disabled={busy} columns="检索问题、预期片段或完整文档名" append={list=>change([...rows.filter(r=>r.some(Boolean)),...list])}/>
      {rows.slice(page.start,page.end).map((row,j)=>{
        const i=page.start+j;
        return <div className="ev-input-row" key={i}><span>{i+1}</span>
          {['检索问题','预期片段或完整文档名'].map((label,k)=><Input disabled={busy} aria-label={label+(i+1)} placeholder={label} key={label}
            value={row[k]} onChange={e=>change(rows.map((r,n)=>n===i?r.map((v,m)=>m===k?e.target.value:v):r))}/>)}
          <Button disabled={busy||rows.length===1} aria-label={'删除第'+(i+1)+'条'} onClick={()=>change(rows.filter((_,n)=>i!==n))}><Trash2/></Button>
        </div>;
      })}
      {page.controls}<Button disabled={busy} onClick={()=>{page.show(rows.length);change([...rows,['','']]);}}><Plus/>添加问题</Button>
    </div>
    <footer className="evalc-row">{error && <span role="alert">{error}</span>}<span className="evalc-spacer"/>
      <Button variant="default" disabled={busy||!name.trim()||!base} onClick={()=>void save()}>保存 {rows.length} 条用例</Button></footer>
  </main>{guard}</>;
}
