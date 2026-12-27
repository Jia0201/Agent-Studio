import { Fragment, useEffect, useId, useRef, useState } from 'react';
import { TrialPane, trialSettings, type Trial } from './RetrievalTrial';
import { HomeLinkArt } from '@/features/studio/HomeLinkArt';
import { useQueries } from '@tanstack/react-query';
import { ArrowLeft, ArrowUp, ChevronDown, ChevronRight, ImagePlus, Plus, RotateCcw, SlidersHorizontal, TextCursorInput, X } from 'lucide-react';
import { api } from '@/shared/api/client';
import { Button, Dialog, DialogContent, DialogTitle, Input, Textarea } from '@/shared/ui';
import { BookIcon, DocumentIcon, ModelUsage } from './KnowledgeItems';
import { Identifier } from './Identifier';
import { Reader, type Target } from './Reader';
import {
  basePath, chunkIdentifier, enhanced, locationLabel, message, processingIssue, useRequest, useScopeKey,
  type Base, type Catalog, type Detail, type Doc, type Result,
} from './api';

const stages = new Map(Object.entries({
  query:'查询处理', index:'读取索引', search:'检索总计', recall:'粗召回', fusion:'融合',
  bm25:'BM25', character:'字符相似度', vector:'向量召回', es_bm25:'ES 全文', es_vector:'ES 向量',
  faq:'FAQ 召回', entity:'实体标签召回', weighted:'加权分数融合', rrf:'RRF 融合', rerank:'模型精排', parent:'父片段', vision:'图像描述',
  context:'追问上下文', query_rewrite:'查询改写', query_decompose:'问题拆解', semantic_confirm:'语义确认', query_expand:'查询扩写', enrichment:'辅助索引',
}));

// Re-encode locally before sending. Bound the full data URL as well as the decoded bytes.
export async function queryImage(file:File) {
  if (!file.size || file.size > 50 * 1024 * 1024 || !/\.(png|jpe?g)$/i.test(file.name) ||
      (file.type && !['image/png','image/jpeg'].includes(file.type))) return;
  const bitmap = await createImageBitmap(file);
  try {
    const canvas = document.createElement('canvas');
    const ctx = canvas.getContext('2d');
    if (!ctx || !bitmap.width || !bitmap.height) return;
    for (const edge of [1536, 1152, 768]) {
      const ratio = Math.min(1, edge / Math.max(bitmap.width, bitmap.height));
      canvas.width = Math.max(1, Math.round(bitmap.width * ratio));
      canvas.height = Math.max(1, Math.round(bitmap.height * ratio));
      ctx.fillStyle = '#fff';
      ctx.fillRect(0, 0, canvas.width, canvas.height);
      ctx.drawImage(bitmap, 0, 0, canvas.width, canvas.height);
      const url = canvas.toDataURL('image/jpeg', .86);
      if (url.startsWith('data:image/jpeg;base64,') && url.length <= 1024 * 1024) return url;
    }
  } finally {
    bitmap.close();
  }
}

type Batch = {base:Base; trial?:boolean; data?:Result; error?:string};
type Round = {text:string; image?:string; batches:Batch[]};
type SearchInput = {query?:string; imageDataUrl?:string};
type PageProps = {baseId:string; catalog?:Catalog; catalogError?:string; back?:()=>void; refresh:()=>void};

export function RetrievalPage({baseId,catalog,catalogError,back,refresh}:PageProps) {
  const scope = useScopeKey();
  const [selection, setSelection] = useState(baseId ? [baseId] : []);
  const [tuning, setTuning] = useState('');
  const [drafts,setDrafts] = useState<Record<string,Trial>>({});
  const trigger = useRef<HTMLButtonElement>(null);
  const save = useRequest<{saved:boolean}>();
  const [query,setQuery] = useState('');
  const [rounds, setRounds] = useState<Round[]>([]);
  const [reader, read] = useState<Target & {chunkRevision?:string}>();
  const [picking, pick] = useState<'select'|'strategy'>();
  const [pending, setPending] = useState(false);
  const inflight = useRef<AbortController | null>(null);
  const latest = useRef<HTMLDivElement>(null);
  const visible = new Set(catalog?.items.map(b => b.id));
  const ids = [...new Set([...selection, ...rounds.flatMap(r => r.batches.map(b => b.base.id))])]
    .filter(id => visible.has(id));
  const queries = useQueries({queries:ids.map(id => ({
    queryKey:[...scope, 'base', id],
    queryFn:({signal}:{signal:AbortSignal}) => api<Detail>(basePath(id),{signal}),
    retry:false, gcTime:0, refetchInterval:5000,
  }))});
  const details = new Map(ids.map((id,i) => [id, queries[i].isSuccess ? queries[i].data : undefined]));
  const selected = selection.map(id => details.get(id)).filter((d):d is Detail => !!d);
  const loaded = !!selected.length && selected.length === selection.length;
  const canImage = loaded && selected.every(d => enhanced(d.processing) && !!d.processing?.multimodal);
  const trials = new Map(selected.map(d => [d.base.id,trialSettings(d,drafts[d.base.id])]));
  const invalid = selected.find(d => trials.get(d.base.id)?.issue);
  const ready = loaded && !invalid && !save.pending;
  const editing = selected.find(d => d.base.id === tuning);
  function tune(id:string) {
    save.reset();
    setTuning(id);
    if (!id) trigger.current?.focus();
  }
  function choose(next:string[]) {
    setSelection(next);
    setDrafts(old => Object.fromEntries(Object.entries(old).filter(([id]) => next.includes(id))));
    if (picking === 'strategy' || (tuning && !next.includes(tuning))) tune(next[0] ?? '');
    pick(undefined);
  }
  async function persist() {
    const override = trials.get(tuning)?.override;
    if (!override || !editing?.base.canManage || !editing.processing?.canConfigure || trials.get(tuning)?.issue) return;
    const response = await save.submit(basePath(tuning)+'/retrieval',override);
    if (response?.saved) {
      setDrafts(old => ({...old,[tuning]:{range:old[tuning]?.range}}));
      refresh();
    }
  }
  const active = reader && details.get(reader.baseId)?.documents.find(d => d.id === reader.documentId &&
    d.revision === reader.revision && (!reader.chunkRevision || d.chunkRevision === reader.chunkRevision));
  useEffect(() => () => inflight.current?.abort(), []);
  useEffect(() => {latest.current?.scrollIntoView?.({block:'start'});}, [rounds.length]);

  async function submit(payload:SearchInput, repeat?:Round) {
    if (!ready || inflight.current || (payload.imageDataUrl && !canImage)) return;
    const controller = new AbortController();
    inflight.current = controller;
    setPending(true);
    const round:Round = {text:payload.query ?? '',image:payload.imageDataUrl,batches:selected.map(({base}) => ({base}))};
    setRounds(prev => [...prev,round]);
    // Context completion may use only a previous question submitted to this same library.
    // Never forward search results or another library's dialogue.
    await Promise.all(selected.map(async ({base,documents,processing}) => {
      let batch:Batch;
      try {
        const trial = trials.get(base.id);
        const rules = processing?.enrichment;
        const previousQuestion = payload.query && rules?.queryRewrite && rules.queryPolicy?.rewrite === 'context'
          ? (repeat ? rounds.slice(0,rounds.indexOf(repeat)) : [...rounds]).reverse()
            .find(r => r.text && r.batches.some(b => b.base.id === base.id && b.data))?.text
          : undefined;
        const data = await api<Result>(basePath(base.id) + '/search', {
          method:'POST',signal:controller.signal,body:JSON.stringify({
            ...payload,mode:payload.imageDataUrl ? 'vector' : 'auto',previousQuestion,...trial?.request,
          }),
        });
        const revisions = new Map(documents.map(doc => [doc.id,doc.chunkRevision]));
        batch = {base,trial:!!Object.keys(trial?.request ?? {}).length,data:{
          ...data,hits:data.hits.map(hit => ({...hit,chunkRevision:hit.chunkRevision ?? revisions.get(hit.documentId)})),
        }};
      } catch (error) {
        batch = {base,error:message(error)};
      }
      if (controller.signal.aborted) return;
      setRounds(prev => prev.map((r,i) => i !== prev.length-1 ? r : {
        ...r,batches:r.batches.map(b => b.base.id === base.id ? batch : b),
      }));
    }));
    if (!controller.signal.aborted) {inflight.current = null; setPending(false);}
  }
  const altered = selected.some(({base}) => drafts[base.id]?.policy || drafts[base.id]?.range);
  return <section className="kb-space kb-retrieval">
    <header className="kb-top">
      {back && <Button variant="ghost" size="icon" aria-label="返回知识库详情" onClick={back}><ArrowLeft/></Button>}
      <h2>检索测试</h2><div className="kb-grow"/>
      {!!rounds.length && <Button variant="ghost" disabled={pending} onClick={() => setRounds([])}>清空记录</Button>}
      <Button ref={trigger} aria-label="查询策略" aria-haspopup="dialog" aria-expanded={!!editing}
        aria-controls={editing ? 'kb-trial' : undefined} disabled={save.pending || (!selected.length && !catalog?.items.length)}
        onClick={() => selected.length ? tune(editing ? '' : (invalid ?? selected[0]).base.id) : pick('strategy')}>
        <SlidersHorizontal/>查询策略{altered && <span className="kb-trial-dot" title="试算中"/>}
      </Button>
    </header>
    <div className="kb-trial-layout">
    <div className="kb-search" data-empty={!rounds.length}>
      <div className="kb-thread" aria-label="检索结果" aria-live="polite">
        {!rounds.length && <div className="kb-start kb-empty">
          <HomeLinkArt art="cards"/>
          <h3>{selection.length ? '测试知识库召回' : '选择要测试的知识库'}</h3>
          <p>{selection.length ? '输入问题，查看命中的切片和得分' : '可同时测试多个知识库，分别查看召回结果'}</p>
        </div>}
        {rounds.map((round,i) => <div key={i} className="kb-round" ref={i === rounds.length-1 ? latest : null}>
          <div className="kb-question-line">
            <Button size="sm" variant="ghost" disabled={!ready || pending || (!!round.image && !canImage)}
              onClick={() => submit(round.image ? {imageDataUrl:round.image} : {query:round.text},round)}>
              <RotateCcw/>重新检索
            </Button>
            <div className="kb-question">{round.image ? <img alt="检索图片" src={round.image}/> : round.text}</div>
          </div>
          {round.batches.map(batch => {
            const detail = details.get(batch.base.id);
            return <section key={batch.base.id} className="kb-results">
              {!detail ? <small>无法读取该知识库，已隐藏结果。</small> : <>
                <header><BookIcon id={batch.base.id}/><strong>{batch.base.name}</strong>
                  <small>{batch.base.knowledgeId || batch.base.id}</small>{batch.trial && <small className="kb-trial-label">试算</small>}
                </header>
                {batch.error ? <p role="alert">{batch.error}</p> : !batch.data ? <p role="status">正在检索…</p> :
                  <Results base={batch.base} data={batch.data} documents={detail.documents} read={read}/>}
              </>}
            </section>;
          })}
        </div>)}
      </div>
      <div className="kb-compose">
        {catalogError ? <div className="kb-controls" role="alert">{catalogError}<Button variant="ghost" size="sm" onClick={refresh}>重试</Button></div>
          : catalog && !catalog.items.length ? <small role="status">当前空间暂无可用的知识库</small>
          : !loaded && !!selection.length && <div className="kb-controls" role="status">
          {selection.some(id => catalog && !visible.has(id)) || queries.some(q => q.isError) ?
            <>无法读取选中的知识库<Button variant="ghost" size="sm" onClick={refresh}>重试</Button></> : '正在读取知识库…'}
        </div>}
        {invalid && invalid !== editing && <div className="kb-controls" role="alert">
          {invalid.base.name} · {trials.get(invalid.base.id)?.issue}
          <Button size="sm" variant="ghost" onClick={() => tune(invalid.base.id)}>调整策略</Button>
        </div>}
        <div className="kb-attachments" aria-label="本次检索知识库">
          <Button size="sm" variant="ghost" disabled={pending || save.pending || !catalog?.items.length} onClick={() => pick('select')}><Plus/>选择知识库</Button>
          {selection.map(id => {
            const base = catalog?.items.find(b => b.id === id);
            return <span key={id} title={base?.knowledgeId || id} data-editing={id === editing?.base.id}>
              <button type="button" aria-label={'调整策略 · ' + base?.name} disabled={save.pending || !details.get(id)}
                onClick={() => tune(id)}>
                <BookIcon id={id}/><strong>{base?.name ?? '不可用'}</strong>
                {(drafts[id]?.policy || drafts[id]?.range) && <i className="kb-trial-dot" title="试算中"/>}
              </button>
              <button type="button" disabled={pending || save.pending} aria-label={'移除 ' + base?.name}
                onClick={() => choose(selection.filter(key => key !== id))}><X/></button>
            </span>;
          })}
        </div>
        <Composer query={query} setQuery={setQuery} selected={!!selection.length} submit={submit} pending={pending} ready={ready} canImage={canImage}/>
      </div>
    </div>
    {editing && <TrialPane selected={selected} detail={editing} draft={drafts[tuning] ?? {}}
      change={trial => {save.reset(); setDrafts(old => ({...old,[tuning]:trial}));}}
      choose={tune} close={() => tune('')} save={persist} pending={save.pending} unknown={save.unknown}
      error={save.error} saved={!!save.data?.saved}/>}
    </div>
    {picking && catalog && <LibraryPicker items={catalog.items} selected={selection}
      close={() => pick(undefined)} save={choose}/>}
    {reader && active && <Reader target={reader} chunkRevision={active.chunkRevision} catalog={catalog} onClose={() => read(undefined)}/>}
  </section>;
}

function LibraryPicker({items,selected,close,save}:{items:Base[];selected:string[];close:()=>void;save:(ids:string[])=>void}) {
  const [search,setSearch] = useState('');
  const [chosen,setChosen] = useState(selected);
  const valid = chosen.filter(id => items.some(b => b.id === id));
  const filtered = items.filter(b => (b.name + ' ' + (b.knowledgeId || b.id)).toLowerCase().includes(search.trim().toLowerCase()));
  return <Dialog open onOpenChange={open => {if (!open) close();}}>
    <DialogContent className="kb-modal kb-picker" aria-describedby={undefined}>
      <header><DialogTitle>选择知识库</DialogTitle>
        <Button size="icon" variant="ghost" aria-label="关闭" onClick={close}><X/></Button></header>
      <Input type="search" placeholder="搜索名称或知识库 ID" aria-label="搜索知识库" value={search} onChange={e => setSearch(e.target.value)}/>
      <div className="kb-pick-list">
        {filtered.map(b => <label key={b.id}>
          <input type="checkbox" checked={chosen.includes(b.id)} onChange={e => setChosen(e.target.checked
            ? [...chosen,b.id] : chosen.filter(id => id !== b.id))}/>
          <span>{b.name}<small>{b.knowledgeId || b.id}</small></span><small>{b.documentCount} 份文档</small>
        </label>)}
        {!filtered.length && <small>没有匹配的知识库</small>}
      </div>
      <footer><Button onClick={close}>取消</Button>
        <Button variant="default" disabled={!valid.length} onClick={() => save(valid)}>确定 ({valid.length})</Button></footer>
    </DialogContent>
  </Dialog>;
}

function Composer({selected,submit,pending,ready:availableBases,canImage,query,setQuery}:{
  selected:boolean;query:string;setQuery:(text:string)=>void;
  submit:(body:SearchInput)=>void;
  pending:boolean;ready:boolean;canImage:boolean;
}) {
  const [byImage, showImage] = useState(false);
  const [image, setImage] = useState('');
  const [formatError, setFormatError] = useState('');
  const [decoding, setDecoding] = useState(false);
  const busy = pending || decoding;
  const ready = availableBases && (byImage ? canImage && !!image : !!query.trim()) && !busy;
  function changeInput(picture:boolean) {
    showImage(picture);
    setFormatError('');
    setImage('');
  }
  async function choose(file?:File) {
    if (!file || busy) return;
    changeInput(true);
    setDecoding(true);
    const url = await queryImage(file).catch(() => undefined);
    setDecoding(false);
    if (!url) setFormatError('无法处理图片，请选择有效的 PNG 或 JPEG，单份上限 50 MiB。');
    else setImage(url);
  }
  return <form className="kb-query" onSubmit={e => {
    e.preventDefault();
    if (!ready) return;
    submit(byImage ? {imageDataUrl:image} : {query:query.trim()});
    if (!byImage) setQuery('');
    setImage('');
  }}>
      {byImage ? !canImage ? <div className="kb-note">{selected ? '所选知识库中有未开启多模态检索的库。' : '请先选择知识库。'}
      </div> : image ? <div className="kb-query-preview">
        <img alt="检索图片预览" src={image}/>
        <Button variant="outline" size="icon" aria-label="移除检索图片" disabled={busy} onClick={() => changeInput(true)}><X/></Button>
      </div> : <label className="kb-drop" onDragOver={e => e.preventDefault()} onDrop={e => {
        e.preventDefault();
        void choose(e.dataTransfer.files[0]);
      }}>
        <ImagePlus/>{decoding ? '正在处理图片…' : '选择或拖入图片'}
        <small>PNG、JPEG · 自动压缩至 1 MiB 以内</small>
        <input type="file" disabled={busy} accept=".png,.jpg,.jpeg" aria-label="检索图片"
          onChange={e => {void choose(e.target.files?.[0]); e.target.value='';}}/>
      </label> :
        <Textarea aria-label="检索词" placeholder="输入问题、关键词或编号" value={query} maxLength={500} rows={2}
          onKeyDown={e => {
            if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) {
              e.preventDefault();
              e.currentTarget.form?.requestSubmit();
            }
          }} onChange={e => {setQuery(e.target.value);}} disabled={pending}/>}
      {formatError && <p role="alert">{formatError}</p>}
      <div className="kb-controls">
        <div className="segment" role="group" aria-label="查询内容">
        <Button variant="ghost" aria-pressed={!byImage} className={!byImage ? 'active' : ''} disabled={busy}
          onClick={() => changeInput(false)}><TextCursorInput/>文本</Button>
        <Button variant="ghost" aria-pressed={byImage} className={byImage ? 'active' : ''} disabled={busy}
          onClick={() => changeInput(true)}><ImagePlus/>图片</Button>
      </div>
        <div className="kb-grow"/>
        <Button type="submit" variant="default" disabled={!ready} loading={pending} loadingLabel="检索中…">
          <ArrowUp/>检索
        </Button>
      </div>
  </form>;
}

function emptyReason(data:Result) {
  const c = data.counts;
  if (!c) return '没有命中的切片';
  if (!c.unique) return '粗召回没有符合条件的切片';
  if (!c.fused) return '没有切片达到融合阈值';
  if (!c.ranked) return data.warnings?.includes('KNOWLEDGE_RERANK_UNAVAILABLE')
    ? '精排不可用，无法核对阈值' : '没有切片通过精排';
  if (!c.confirmed) return '没有切片通过语义确认';
  return '没有命中的切片';
}

function Results({base,data,documents,read}:{
  base:Base;data:Result;documents:Doc[];read:(target:Target & {chunkRevision?:string})=>void;
}) {
  const hits = data.hits.filter(h => documents.some(d => d.id === h.documentId && d.revision === h.revision &&
    (!h.chunkRevision || h.chunkRevision === d.chunkRevision)));
  return <>
    {!data.hits.length && <p className="kb-miss">{emptyReason(data)}</p>}
    <details className="kb-diagnostics">
      <summary>召回明细{data.counts && ' · 去重 ' + data.counts.unique + ' → 返回 ' + data.counts.returned}</summary>
      <div>
        <ModelUsage usage={data.usage}/>
        {!!data.stages?.length && <div className="kb-stages" aria-label="实际检索步骤">
          {data.stages.map((stage,i) => <Fragment key={i}>{i > 0 && <ChevronRight/>}<span>{stages.get(stage) ?? '其他处理'}</span></Fragment>)}
        </div>}
        {data.counts && <div className="kb-trace">
          <small>BM25 {data.counts.bm25} · 字符 {data.counts.character} · FAQ {data.counts.faq} · 实体标签 {data.counts.entity} · 向量 {data.counts.vector}</small>
          <div>去重后 {data.counts.unique}
            {data.mode === 'hybrid' && ' → 融合后 ' + data.counts.fused}
            {data.stages?.includes('rerank') && ' → 精排后 ' + data.counts.ranked}
            {data.stages?.includes('semantic_confirm') && ' → 语义确认后 ' + data.counts.confirmed}
            {' → 返回 ' + data.counts.returned}
          </div>
        </div>}
        {data.timings && !!Object.keys(data.timings).length && <div className="kb-stages" aria-label="分阶段耗时">
          {Object.entries(data.timings).map(([key,ms]) => <span key={key}>{stages.get(key) ?? key} {ms} ms</span>)}
        </div>}
        {!!data.queryVariants?.length && <div className="kb-variants">
          <small>实际查询</small>
          {data.queryVariants.map((text,i) => <span key={i}>
            {data.queryOrigins?.[i] && <b>{stages.get(data.queryOrigins[i])} · </b>}{text}
          </span>)}
        </div>}
        {hits.length > 1 && <details className="kb-compare">
          <summary>召回分值对比</summary>
          <small>各列评分尺度不同，请在同一列内比较。横线表示该路未命中或未执行。</small>
          <div><table aria-label="片段分值对比">
            <thead><tr><th>文档与片段</th><th>BM25</th><th>字符</th><th>ES</th><th>FAQ</th><th>实体标签</th><th>向量</th><th>{data.mode !== 'hybrid' ? '初排' : data.stages?.includes('weighted') ? '加权分' : 'RRF'}</th><th>精排</th><th>最终</th></tr></thead>
            <tbody>{hits.map((hit,i) => <tr key={i}>
              <th title={hit.name}>{i+1}. {hit.name} #{hit.chunk.index+1}</th>
              {[hit.lexicalRank ? hit.bm25Relative ?? hit.bm25 : undefined,hit.characterRank ? hit.similarity : undefined,
                hit.elasticRelative ?? hit.elasticScore, hit.faqScore, hit.entityScore, hit.vectorScore, hit.fusionScore ?? hit.rrfScore, hit.rerankScore, hit.score]
                .map((value,n) => <td key={n}>{value == null ? '—' : value.toFixed(4)}</td>)}
            </tr>)}</tbody>
          </table></div>
        </details>}
      </div>
    </details>
    {!!data.warnings?.length && <div className="kb-warning" role="alert">
      {data.warnings.map((warning,i) => <p key={i}>{processingIssue(warning)}</p>)}
    </div>}
    {hits.length < data.hits.length && <small>已隐藏失效的文档版本，请重新检索。</small>}
    {hits.map(h => <MatchCard key={chunkIdentifier(h.documentId,h.chunk)}
      hit={h} position={data.hits.indexOf(h)+1}
      fusion={data.mode === 'hybrid' ? (data.stages?.includes('weighted') ? '加权分' : 'RRF') : undefined}
      open={() => read({baseId:base.id,documentId:h.documentId,revision:h.revision,chunkRevision:h.chunkRevision,
        name:h.name,index:h.chunk.index})}/>)}
  </>;
}

function MatchCard({hit:h,position,fusion,open}:{
  hit:Result['hits'][number];position:number;fusion?:string;open:()=>void;
}) {
  const [expanded,setExpanded] = useState(false);
  const contentId = useId();
  const {chunk} = h;
  const heading = chunk.heading && chunk.heading !== h.name ? chunk.heading : '';
  const text = chunk.kind === 'image' ? chunk.caption || '查看原图' : chunk.text;
  // For large tables preview the matching window, but allow reading the whole chunk.
  const excerpt = chunk.matchStart != null && chunk.matchLength
    ? text.slice(chunk.matchStart,chunk.matchStart + chunk.matchLength) : text;
  const label = '切片 #' + (chunk.index+1);
  return <article className="kb-match">
    <div className="kb-match-head">
      <button className="kb-hit" type="button" onClick={open} title={'查看原文 · ' + h.name}>
        <DocumentIcon name={h.name}/><strong>{position}. {h.name}</strong><ChevronRight/>
      </button>
      <b title={String(h.score)}>最终得分 {scoreText(h.score)}</b>
      <ChevronDown className="kb-match-arrow" aria-hidden/>
    </div>
    <div className="kb-locator">
      <small>{label} · {chunk.table && '表格 · '}{locationLabel(chunk,h.name)}</small>
      <Identifier id={chunkIdentifier(h.documentId,chunk)} label="切片 ID"/>
    </div>
    <button type="button" className="kb-match-body" aria-expanded={expanded} aria-describedby={contentId}
      aria-label={(expanded ? '收起' : '展开') + h.name + ' ' + label} onClick={()=>setExpanded(value=>!value)}>
      {expanded ? <span id={contentId} className="kb-match-full">
        {heading && <strong>{heading}</strong>}
        {text}
        {chunk.imageCaptions?.map((caption,i) => <span key={i} className="kb-figure-hit">
          <strong>附图 {i+1}</strong>{caption}
        </span>)}
      </span> : <span id={contentId} className="kb-match-preview">
        {[heading,excerpt,...(chunk.imageCaptions ?? [])].filter(Boolean).join(' ')}
      </span>}
    </button>
    {expanded && <div className="kb-scores">
      {h.exact && <span className="studio-status studio-status--succeeded">原文匹配</span>}
      <Score label="BM25" rank={h.lexicalRank} value={h.bm25Relative ?? h.bm25}/>
      <Score label="ES" rank={h.elasticRank} value={h.elasticRelative ?? h.elasticScore}/>
      <Score label="向量" rank={h.vectorRank} value={h.vectorScore}/>
      <Score label="字符相似度" rank={h.characterRank} value={h.similarity}/>
      <Score label="FAQ" rank={h.faqRank} value={h.faqScore}/>
      <Score label="实体标签" rank={h.entityRank} value={h.entityScore}/>
      {fusion && <Score label={fusion} value={h.fusionScore ?? h.rrfScore}/>}
      <Score label="精排" value={h.rerankScore}/>
      {h.fusionRank != null && h.rerankScore != null && <span>精排前 #{h.fusionRank} → #{position}</span>}
    </div>}
  </article>;
}

function scoreText(value:number) {
  return value !== 0 && Math.abs(value) < .0001 ? value.toPrecision(4) : value.toFixed(4);
}
function Score({label,rank,value}:{label:string;rank?:number;value?:number}) {
  if (rank === 0 || value == null || !Number.isFinite(value)) return null;
  return <span title={String(value)}>{label}{rank ? ' 第 ' + rank + ' 名' : ''} {scoreText(value)}</span>;
}
