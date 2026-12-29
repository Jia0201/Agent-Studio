import { useEffect, useRef, useState } from 'react';
import { ArrowLeft, ArrowUpRight, Check, ChevronRight, CircleAlert, Pause, LoaderCircle } from 'lucide-react';
import { prettySize } from './Manage';
import { Button } from '@/shared/ui';
import { commitStudioLocation } from '@/router';
import { Identifier } from './Identifier';
import { ModelUsage } from './KnowledgeItems';
import { chunkIdentifier, defaultRetrieval, locationLabel, message, processingIssue, useDetail, type Doc, type Result, type Retrieval } from './api';
import { useActivity, useResumeTask } from './activity';

export type Activity = {
  id:string;baseId:string;month?:string;name:string;source:string;query:string;time:number;updated:number;started:number;
  generation?:string;revision?:string;stage:string;progress:number;status:string;position?:number;mode:string;tookMs:number;count:number;
};
const operations = {describe:'图片理解',embed:'向量化',generate:'内容生成',summary:'知识库摘要'};
type StepCall = {
  op:keyof typeof operations;time:number;ms:number;count:number;chunk?:number;model?:string;version?:number;
  tokens?:number;chars?:number;dimensions?:number;failed?:boolean;
};
type Step = {stage:string;time:number;progress:number;updated:number;calls?:StepCall[];
  item?:{ordinal:number;total:number;chunk:number}};
type Job = {generation:string;revision?:string;canResume?:boolean;canRetry?:boolean;nextStage?:string;document:Doc;status:string;started:number;updated:number;error?:string;
  lanes?:number;elastic?:boolean;dimensions?:number;chunkCount?:number;
  steps:Step[];inputChunks?:number;resumes?:number;pictures?:number;terms?:number;vectorBytes?:number;
  featureTotals?:Record<string,number>};
type Sample = {rank:number;score:number;documentId:string;name:string;chunkId:string;index:number;fusionRank?:number};
type Trace = {
  preparation?:{stage:string;ms:number;output:string[];failed?:boolean;sharedCall?:boolean}[];
  rounds?:{term:string;ms:number;channels:Record<string,{samples?:Sample[];count?:number;elastic?:boolean;local?:boolean}>}[];
  fused?:Sample[];reranked?:Sample[];confirmed?:Sample[];rerankInputs?:number;rerankQuery?:string;imageQuery?:string;effectiveSemanticWeight?:number;
};
type RecordData = Activity & Result & {error?:string;limit:number;trace?:Trace;
  policy:Partial<Retrieval>&{revision:string;modelRerank:boolean;queryRewrite:boolean;queryExpand:boolean;
    queryDecompose:boolean;semanticConfirm:boolean;rewrite?:string;expand?:string;limit?:number}};
const labels:Record<string,string>={
  pending:'排队中',paused:'待继续',processing:'加工中',ready:'已完成',failed:'失败',outdated:'已失效',hit:'命中',empty:'未命中',
  parse:'解析与切片',vision:'图片理解',enrichment:'切片增强',embedding:'向量化',index:'写入索引',
  query:'查询处理',query_rewrite:'Query 改写',query_expand:'Query 扩写',query_decompose:'复杂问题拆解',context:'追问补全',
  bm25:'BM25',character:'字符相似度',faq:'FAQ',entity:'实体标签',es_bm25:'ES 全文',vector:'向量',
  hybrid:'混合检索',text:'关键词',auto:'自动',normalize:'语句规范化',keywords:'关键词提取',synonyms:'同义词',aliases:'别名',domain:'领域词汇',
  weighted:'加权分数融合',rrf:'RRF 融合',rerank:'模型精排',
};
export const stageName=(stage:string)=>labels[stage] || stage;
export const modeName=(mode:string)=>mode==='vector'?'向量检索':stageName(mode);
export const duration=(ms:number)=>ms<1000 ? ms+' ms' : ms<60000 ? (ms/1000).toFixed(2)+' 秒' :
  Math.floor(ms/60000)+' 分 '+Math.floor(ms%60000/1000)+' 秒';
export const when=(time:number)=>new Date(time).toLocaleString('zh-CN',{timeZone:'Asia/Shanghai',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',second:'2-digit'});
const score=(n:number)=>Number(n.toFixed(5));
export function Status({value,count}:{value:string;count?:number}) {
  return <span className="ka-status" data-state={value}>{stageName(value)}{value==='hit'?' '+count+' 条':''}</span>;
}
type ActionProps = {baseId:string;docId:string;generation:string;revision:string;status:string;name?:string};
export function TaskAction({baseId,docId,generation,revision,status,name}:ActionProps) {
  const request=useResumeTask();
  const label=status==='failed'?'重新加工':'开始加工';
  return <>
    <Button type="button" size="sm" variant={name?'outline':'default'} className="ka-start"
      aria-label={name?label+' '+name:label} disabled={request.pending || request.unknown || request.data?.accepted}
      onClick={()=>void request.start(baseId,docId,generation,revision)}>
      {request.pending?'提交中…':request.data?.accepted?'已提交':label}
    </Button>
    {request.error && <span className="ka-warning" role="alert">{request.error}</span>}
  </>;
}
type Props={kind:'tasks'|'recalls';id:string;baseId:string;month:string;name?:string;back:()=>void};
export function ActivityDetail({kind,id,baseId,month,name,back}:Props) {
  const task=kind==='tasks';
  const detail=useActivity<Job|RecordData>(kind,{baseId,id,...(!task && {month})},task);
  const data=detail.data;
  return <section className="ka-detail" aria-label={task?'加工任务详情':'召回记录详情'}>
    <div className="ka-detail-head">
      <Button variant="ghost" size="icon" aria-label="返回列表" onClick={back}><ArrowLeft/></Button>
      <h2>{task?'加工任务详情':'召回记录详情'}</h2>
      <Button variant="outline" onClick={()=>commitStudioLocation('/knowledge?resource='+baseId+(task?'&document='+id:''))}>
        {name || '知识库'}<ArrowUpRight/></Button>
    </div>
    {detail.isError?<div className="ka-empty" role="alert">{message(detail.error)}</div>:
      !data?<div className="ka-empty" role="status">正在加载…</div>:
      <div className="ka-scroll"><div className="ka-inner" data-task={task}>
        {'document' in data?<JobDetail key={data.generation} baseId={baseId} job={data}/>:<RecallDetail record={data}/>}
      </div></div>}
  </section>;
}

const stepTitles:Record<string,string>={pending:'等待调度',ready:'发布结果',paused:'中断记录',failed:'失败原因',outdated:'版本检查'};
const stepTitle = (key:string) => stepTitles[key] || stageName(key);
const phaseKeys = ['pending','parse','vision','enrichment','embedding','index','ready'];
const plannedStep:Record<string,string>={
  pending:'等待分配加工线程', parse:'解析原件并按文档的切片设置生成片段',
  vision:'提取图片内容并关联到原文位置', enrichment:'为切片生成已启用的增强内容',
  embedding:'分批生成切片向量', index:'写入关键词与向量索引', ready:'发布新版本供检索使用',
};
const featureNames:Record<string,string>={chunkSummary:'摘要',faq:'FAQ 问答对',entities:'实体',keywords:'关键词',times:'时间'};
function JobDetail({baseId,job}:{baseId:string;job:Job}) {
  const {document:doc,steps,status}=job;
  const [choice,select]=useState<{index:number;stage:string}>();
  const live=['processing','pending'].includes(status);
  const focus=useRef<HTMLButtonElement>(null);
  // A pause describes the last running phase. Only another actual attempt adds steps.
  const paused=status==='paused';
  const stages=steps.map(step=>step.stage);
  if(paused && stages.at(-1)==='paused') stages.pop();
  if(!stages.length) stages.push(paused ? job.nextStage || 'parse' : doc.indexStage || status);
  if(!live && !paused && stages.at(-1)!==status) stages.push(status);
  const active=stages.length-1;
  if(live || paused) {
    const start=phaseKeys.indexOf(stages[active])+1;
    for(const key of phaseKeys.slice(Math.max(0,start))) {
      if(key==='vision' && doc.processing && !doc.processing.multimodal) continue;
      if(key==='enrichment' && doc.processing && !Object.values(doc.processing.enrichment).some(Boolean)
          && !doc.processing.multimodal && doc.processing.chunking.mode!=='semantic' && !doc.manual) continue;
      stages.push(key);
    }
  }
  const index=choice && stages[choice.index]===choice.stage ? choice.index : active;
  useEffect(()=>{ focus.current?.scrollIntoView?.({block:'nearest',inline:'nearest'}); },[index]);
  const phase=stages[index];
  const step=index<=active && steps[index]?.stage===phase ? steps[index] : undefined;
  const progress=status==='ready'?100:doc.indexProgress ?? steps.at(-1)?.progress ?? 0;
  const now=live?Date.now():job.updated;
  function elapsed(i:number) {
    const current=steps[i];
    if (i>active || !current || ['ready','paused','failed','outdated'].includes(current.stage)) return;
    const next=steps[i+1];
    if(next?.stage==='pending' || (paused && i===active && !next)) return;
    return duration(Math.max(0,(next?.time ?? now)-current.time));
  }
  const state=(i:number)=> i>active ? '未开始' : paused && i===active ? '已中断' : ['failed','paused','outdated'].includes(stages[i]) ?
    stageName(stages[i]) : stages[i+1]==='failed' ? '失败' : ['paused','pending'].includes(stages[i+1]) ?
      '已中断' : i===active && live ? stageName(status) : '已完成';
  return <>
    <div className="ka-summary">
      <h3 title={doc.name}>{doc.name}</h3><Status value={status}/>
      <span>{progress}%</span>
      <time>提交于 {when(job.started)}</time>
      <Identifier id={job.generation} label="任务 ID"/>
    </div>
    {(job.error || doc.indexError) && <p role="alert">{processingIssue(job.error || doc.indexError)}</p>}
    <div className="ka-trace-label"><strong>加工链路</strong>
      {(paused || (status==='failed' && job.canRetry)) && <div className="ka-resume">
        {paused && <span>{job.nextStage===stages[active] ? '从「'+stepTitle(stages[active])+'」继续' :
          '上次停在「'+stepTitle(stages[active])+'」'}</span>}
        {(paused ? job.canResume : job.canRetry) && job.revision &&
          <TaskAction key={job.revision} baseId={baseId} docId={doc.id} generation={job.generation}
            revision={job.revision} status={status}/>}
      </div>}
      {live && choice!==undefined && <Button variant="ghost" size="sm" onClick={()=>select(undefined)}>跟随当前步骤</Button>}
    </div>
    <nav className="ka-track" aria-label="加工步骤">
      {stages.map((key,i)=>{
        const itemState=state(i);
        return <div className="ka-node" key={i}>
          <button type="button" ref={index===i?focus:undefined} aria-pressed={index===i} aria-controls="ka-step-detail"
            data-state={itemState} onClick={()=>select({index:i,stage:key})}>
            <span aria-hidden="true">{itemState==='已完成'?<Check/>:itemState==='失败'?<CircleAlert/>:
              itemState==='加工中'?<LoaderCircle/>:['已中断','待继续'].includes(itemState)?<Pause/>:i+1}</span>
            <b>{stepTitle(key)}</b>
            <small>{itemState}{elapsed(i) && ' · '+elapsed(i)}</small>
          </button>
          {i<stages.length-1 && <ChevronRight aria-hidden size={15}/>}
        </div>;
      })}
    </nav>
    <section key={index} id="ka-step-detail" className="ka-inspect" aria-label="步骤详情">
      <header><h3>{stepTitle(phase)}</h3><small>{state(index)}</small>
        {step && <time>{when(step.time)}{elapsed(index) && ' · '+elapsed(index)}</time>}
      </header>
      {index>active ? <p className="ka-note">{plannedStep[phase]}</p> :
        <StepFacts job={job} phase={phase} step={step} active={index===active && live}/>}
      {!!step?.calls?.length && <CallList calls={step.calls}/>}
      {step && !step.calls?.length && ['vision','embedding','enrichment'].includes(phase) &&
        <p className="ka-note">{index===active && live ? '等待模型返回调用结果' : '此步骤没有逐次调用记录'}</p>}
    </section>
  </>;
}

function StepFacts({job,phase,step,active}:{job:Job;phase:string;step?:Step;active:boolean}) {
  const doc=job.document, plan=doc.processing, cut=plan?.chunking;
  const mode=cut?.mode || doc.chunkMode || 'auto';
  const strategy:Record<string,string>={auto:'按文件结构',semantic:'语义切片',paragraph:'段落切片',fixed:'定长切片',qa:'问答对切片'};
  const fields:[string,string|number][]=[];
  const add=(label:string,value:string|number|undefined)=>{if(value!=null && value!=='') fields.push([label,value]);};
  switch(phase) {
    case 'pending':
      add('文档',doc.name); add('文件大小',prettySize(doc.size)); add('目录',doc.folder || '根目录');
      add('入队时间',when(step?.time ?? job.started));break;
    case 'parse':
      add('输入文件',doc.name);add('文件大小',prettySize(doc.size));
      add('切片方式',(plan?.parentChild?'父子切片 · ':'')+(strategy[mode] || mode));
      if(cut) {
        add('切片长度',cut.size+' 字');add('重叠长度',cut.overlap+' 字');
        if(plan?.parentChild) add('父片长度',cut.parentSize+' 字');
        if(cut.headingLevel) add('标题层级','切到 '+cut.headingLevel+' 级标题');
        if(cut.tableMode) add('表格',cut.tableMode==='whole'?'保留整表':'每 '+(cut.rowsPerChunk??1)+' 行切分');
        if(cut.mode==='semantic') add('切分阈值',cut.semanticThreshold);
      }
      add('初始切片',job.inputChunks ?? doc.chunkCount);add('最终切片',job.chunkCount);break;
    case 'vision':
      add('图片来源',doc.mimeType?.startsWith('image/')?'独立图片':'文档内嵌图片');
      if(step?.item) {
        add(active?'正在处理':'处理位置','第 '+step.item.ordinal+' / '+step.item.total+' 张');
        add('所在切片','#'+step.item.chunk);
      }
      add('已保存图片',job.pictures); break;
    case 'enrichment':
      add('输入切片',job.chunkCount ?? doc.chunkCount);
      for(const [key,label] of Object.entries(featureNames)) {
        if(job.featureTotals?.[key] || plan?.enrichment[key as keyof typeof plan.enrichment])
          add(label,job.featureTotals?.[key] ?? (job.featureTotals?0:'已开启'));
      }
      if(doc.enrichmentFailures) add('失败切片',doc.enrichmentFailures);break;
    case 'embedding':
      add('切片数',job.chunkCount ?? doc.chunkCount);add('向量维度',job.dimensions);
      add('每片向量数',job.lanes);if(job.vectorBytes) add('向量大小',prettySize(job.vectorBytes));break;
    case 'index':
      add('索引切片',job.chunkCount ?? doc.chunkCount);add('向量维度',job.dimensions);add('词项数',job.terms);
      if(job.elastic!==undefined) add('Elasticsearch',job.elastic?'已写入':'未写入');break;
    case 'ready':
      add('已发布切片',job.chunkCount ?? doc.chunkCount);add('向量维度',job.dimensions);add('词项数',job.terms);
      if(job.elastic!==undefined) add('Elasticsearch',job.elastic?'已写入':'未写入');
      if(doc.processingMs!=null) add('总用时',duration(doc.processingMs)); break;
    case 'paused':add('继续步骤',stepTitle(job.nextStage || 'parse'));add('上次进度',(doc.indexProgress || 0)+'%');break;
    case 'failed':add('失败原因',processingIssue(job.error || doc.indexError));break;
    case 'outdated':add('处理建议','请使用最新文档与加工配置重建索引');break;
  }
  if(active) add('最近更新',when(step?.updated ?? job.updated));
  return <><dl className="ka-facts">{fields.map(([key,value])=><div key={key}><dt>{key}</dt><dd>{value}</dd></div>)}</dl>
    {phase==='ready' && <ModelUsage usage={doc.usage}/>}</>;
}

function CallList({calls}:{calls:StepCall[]}) {
  const [size,setSize]=useState(20);
  return <div className="ka-invocations">
    <strong>模型调用 · {calls.length}</strong>
    <table><thead><tr>{['序号','开始时间','模型','输入','返回','Token','耗时'].map(v=><th key={v}>{v}</th>)}</tr></thead>
      <tbody>{calls.slice(0,size).map((call,i)=><tr key={i}>
        <td>{i+1}</td><td>{when(call.time)}</td>
        <td>{call.op === 'summary' && call.model && '知识库摘要 · '}{call.model || operations[call.op]}
          {call.version?' · v'+call.version:''}</td>
        <td>{call.chunk?'切片 #'+call.chunk:call.op==='describe'?'原图':call.count+' 条'}</td>
        <td>{call.failed?'调用失败':call.dimensions?call.dimensions+' 维':call.chars!=null?call.chars+' 字':'已返回'}</td>
        <td>{call.tokens??'—'}</td><td>{duration(call.ms)}</td>
      </tr>)}</tbody></table>
    {size<calls.length && <Button variant="ghost" onClick={()=>setSize(x=>x+20)}>查看更多调用</Button>}
  </div>;
}

function Samples({rows}:{rows:Sample[]}) {
  return <div className="ka-samples">{rows.map(item=><div key={item.chunkId}>
    <span>#{item.rank}</span><span>{item.name} · 切片 #{item.index+1}</span>
    {item.fusionRank!==undefined && item.fusionRank!==item.rank && <small>原 #{item.fusionRank}</small>}
    <code>{score(item.score)}</code><small>{item.chunkId}</small>
  </div>)}</div>;
}

function IndexWarning({record}:{record:RecordData}) {
  const detail=useDetail(record.baseId);
  const docs=detail.isSuccess ? detail.data.documents : undefined;
  const issues=docs?.filter(d=>d.indexStatus && d.indexStatus!=='ready');
  const historic=record.warnings?.filter(w=>w==='KNOWLEDGE_REINDEX_REQUIRED'||w.startsWith('KNOWLEDGE_RECALL_'));
  return <div className="ka-index-warning">
    {historic?.map(code=><p key={code}>当时{code==='KNOWLEDGE_REINDEX_REQUIRED'?'部分文档缺少可用索引。':processingIssue(code)}</p>)}
    {issues?.length ? <div>当前有 {issues.length} 份文档未就绪
      {issues.slice(0,3).map(doc=><Button key={doc.id} variant="ghost" size="sm"
        onClick={()=>commitStudioLocation('/knowledge?resource='+record.baseId+'&document='+doc.id)}>
        {doc.name} · {doc.indexStatus==='unconfigured'?'未配置':stageName(doc.indexStatus!)}<ArrowUpRight/>
      </Button>)}
    </div> : docs && <span>{docs.length?'当前文档索引均已就绪':'当前库暂无文档'}</span>}
  </div>;
}

function RecallDetail({record:r}:{record:RecordData}) {
  const p={...defaultRetrieval,...r.policy};
  const t=r.trace || {};
  const c=r.counts;
  const stages=r.stages || [];
  const thresholdNames:Record<string,string>={bm25Min:'BM25',vectorMin:'余弦',entityMin:'实体标签',faqMin:'FAQ',fusionMin:'融合',rerankMin:'精排'};
  const editNames:Record<string,string>={query_rewrite:p.rewrite||'normalize',query_expand:p.expand||'synonyms'};
  const rank=stages.includes('rrf')?'RRF 融合':stages.includes('weighted')?'加权分数融合':'候选排序';
  return <>
    <div className="ka-heading"><h3>{r.query}</h3><Status value={r.status} count={r.count}/></div>
    <div className="ka-meta"><span>{when(r.time)}</span><span>{r.source==='test'?'检索测试':'Agent'}</span>
      <span>{modeName(r.mode)}</span><span>用时 {duration(r.tookMs)}</span><ModelUsage usage={r.usage}/></div>
    <Identifier id={r.id} label="记录 ID"/>
    <h4>当次策略</h4>
    <div className="ka-strategy">
      <span>版本 {p.revision}</span><span>单路召回 {p.recallDepth}</span><span>返回上限 {r.limit}</span>
      {r.mode==='hybrid' && <><span>关键词 {Math.round((1-p.semanticWeight)*100)}% · 语义 {Math.round(p.semanticWeight*100)}%</span>
        {p.fusion!=='weighted'&&!p.modelRerank && <span>RRF K {p.rrfK}</span>}</>}
      {p.modelRerank && <span>精排候选 {p.rerankDepth}</span>}
      {Object.entries(r.thresholds || {}).map(([key,v])=><span key={key}>{thresholdNames[key]} ≥ {v}</span>)}
    </div>
    {r.error && <p role="alert">{processingIssue(r.error)}</p>}
    {r.warnings?.some(w=>w==='KNOWLEDGE_REINDEX_REQUIRED'||w.startsWith('KNOWLEDGE_RECALL_')) && <IndexWarning record={r}/>}
    {r.warnings?.filter(w=>w!=='KNOWLEDGE_REINDEX_REQUIRED'&&!w.startsWith('KNOWLEDGE_RECALL_'))
      .map(w=><p className="ka-warning" key={w}>{processingIssue(w)}</p>)}
    {!r.error && <>
      <h4>召回链路</h4>
      <ol className="ka-flow">
        {stages.includes('context') && <li>已使用上文补全问题</li>}
        {t.preparation?.map(step=><li key={step.stage} data-error={step.failed}>
          <div className="ka-step"><b>{stageName(step.stage)}</b>
            {editNames[step.stage] && <span>{stageName(editNames[step.stage])}</span>}
            <time>{step.sharedCall ? (step.stage==='query_expand' ? '与改写共用一次调用' : '合并用时 '+duration(step.ms)) : duration(step.ms)}</time></div>
          {step.failed?<p>本次未完成，保留原始查询</p>:step.output.length?step.output.map(q=><p key={q}>{q}</p>):<p>未产生新的检索词</p>}
        </li>)}
        <li><div className="ka-step"><b>读取索引</b><time>{duration(r.timings?.index ?? 0)}</time></div></li>
        {t.imageQuery && <li><b>图片理解</b><p>{t.imageQuery}</p></li>}
        <li><div className="ka-step"><b>多路召回</b><span>去重后 {c?.unique} 片</span><time>{duration(r.timings?.recall ?? 0)}</time></div>
          {t.rounds?.map((round,i)=><div className="ka-round" key={i}>
            <strong>{i===0?'原始查询':stageName(r.queryOrigins?.[i-1] || 'query')} · {round.term || '图片检索'}</strong>
            <div className="ka-routes">{Object.entries(round.channels).map(([key,lane])=><details key={key}>
              <summary>{stageName(key)}{lane.elastic?' · ES':''}{lane.local?' · 本地':''} · {lane.count || 0} 片</summary>
              {lane.samples?.length?<Samples rows={lane.samples}/>:<small>未命中</small>}
              {(lane.count || 0)>5 && <small>展示前 5 个候选</small>}
            </details>)}</div>
          </div>)}
        </li>
        {c && <li><div className="ka-step"><b>{rank}</b><span>{c.unique} → {c.fused} 片</span><time>{duration(r.timings?.fusion ?? 0)}</time></div>
          {t.fused?.length ? <details><summary>查看排序前 {t.fused.length} 片</summary><Samples rows={t.fused}/></details> : null}</li>}
        {c && (p.modelRerank||stages.includes('rerank')) && <li><div className="ka-step"><b>模型精排</b>
          <span>{t.rerankInputs ? '送入 '+t.rerankInputs+' 片，保留 '+c.ranked+' 片':'本次未执行'}</span>
          <time>{duration(r.timings?.rerank ?? 0)}</time></div>
          {t.rerankQuery && <p>精排查询　{t.rerankQuery}</p>}
          {t.reranked?.length ? <details><summary>查看精排前 {t.reranked.length} 片</summary><Samples rows={t.reranked}/></details>:null}</li>}
        {c && p.semanticConfirm && <li><div className="ka-step"><b>语义确认</b><span>{stages.includes('semantic_confirm')?
          c.ranked+' → '+c.confirmed+' 片':r.warnings?.includes('KNOWLEDGE_CONFIRM_FAILED')?'确认失败':'本次未执行'}</span>
          {r.timings?.semantic_confirm!==undefined && <time>{duration(r.timings.semantic_confirm)}</time>}</div></li>}
        <li><b>返回 {r.count} 个切片{stages.includes('parent')?' · 已回填父片段':''}</b></li>
      </ol>
      {r.hits?.map((hit,i)=><article key={chunkIdentifier(hit.documentId,hit.chunk)} className="ka-hit">
        <div className="ka-heading"><b>#{i+1}　{hit.name}</b><strong>{score(hit.score)}</strong></div>
        <div className="ka-meta">切片 #{hit.chunk.index+1} · {locationLabel(hit.chunk,hit.name)}</div>
        <Identifier label="切片 ID" id={chunkIdentifier(hit.documentId,hit.chunk)}/>
        <p>{hit.chunk.text || '源文档已变更或不可用'}</p>
        <div className="ka-meta">
          {!!hit.lexicalRank && <span>BM25 {score(hit.bm25Relative ?? hit.bm25)}</span>}
          {!!hit.elasticRank && <span>ES {score(hit.elasticRelative ?? 0)}</span>}
          {hit.vectorScore!==undefined && <span>余弦 {score(hit.vectorScore)}</span>}
          {hit.faqScore!==undefined && <span>FAQ {score(hit.faqScore)}</span>}
          {hit.entityScore!==undefined && <span>实体 {score(hit.entityScore)}</span>}
          {hit.fusionScore!==undefined && <span>{rank} {score(hit.fusionScore)}</span>}
          {hit.rerankScore!==undefined && <span>精排 {score(hit.rerankScore)}</span>}
        </div>
      </article>)}
    </>}
  </>;
}
