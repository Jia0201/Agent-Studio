import { useEffect, useRef, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { ChevronLeft, ChevronRight, Download, FileText, Link2, Pencil, Terminal, X } from 'lucide-react';
import { api, apiResponse } from '@/shared/api/client';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle, Input, Select, Textarea } from '@/shared/ui';
import { useEditorGuard } from '@/features/studio/useNavigationGuard';
import { ModelUsage } from './KnowledgeItems';
import { chunkIdentifier, docPath, locationLabel, message, useRequest, useScopeKey, type Catalog, type Chunk, type Doc, type Original } from './api';
import '@/shared/styles/settings.css';
import './knowledge.css';

import { Identifier } from './Identifier';

export type Target = {baseId: string; documentId: string; revision: string; name: string; index?: number};
type Props = {target: Target; chunkRevision?:string; catalog?: Catalog; onClose: () => void; onEdited?:(doc:Doc)=>void};

function ImageLink({path}: {path:string}) {
  const [status, setStatus] = useState<'copied'|'manual'>();
  const url = new URL(path, window.location.origin).href;
  return <>
    <Button onClick={async () => {
      try {await navigator.clipboard.writeText(url); setStatus('copied');}
      catch {setStatus('manual');}
    }}><Link2/>{status === 'copied' ? '链接已复制' : '复制原图链接'}</Button>
    {status === 'manual' && <Input readOnly aria-label="原图链接" value={url} onFocus={e => e.target.select()}/>}
  </>;
}

export function OriginalImage({target, mimeType, embeddedPath, label}: {target:Target; mimeType:string; embeddedPath?:string; label?:string}) {
  const [url, setUrl] = useState('');
  const [failed, fail] = useState(false);
  const {baseId,documentId} = target;
  useEffect(() => {
    const controller = new AbortController();
    const {signal} = controller;
    let preview = '';
    async function load() {
      const response = await apiResponse(embeddedPath ?? docPath(baseId,documentId) + '/original', {signal, cache:'no-store', redirect:'error'});
      if (embeddedPath && response.headers.get('Content-Type')?.split(';')[0] !== 'image/jpeg') throw new Error('Invalid preview');
      const blob = await response.blob();
      if (signal.aborted) return;
      preview = URL.createObjectURL(blob.slice(0, blob.size, mimeType));
      setUrl(preview);
    }
    void load().catch(() => {if (!signal.aborted) fail(true);});
    return () => {
      controller.abort();
      if (preview) URL.revokeObjectURL(preview);
    };
  }, [baseId,documentId,mimeType,embeddedPath]);
  if (failed) return <p role="alert">无法预览图片，请尝试下载原件。</p>;
  return url ? <img className="kb-original-image" src={url} alt={label ?? target.name} onError={() => fail(true)}/> :
    <p role="status">正在读取图片…</p>;
}

export function EmbeddedImages({chunk,target}:{chunk:Chunk;target:Target}) {
  const [selected, setSelected] = useState<string>();
  const root = '/api' + docPath(target.baseId,target.documentId) + '/images/';
  const images = chunk.imageUrls?.flatMap((url,i) =>
    url.startsWith(root) && /^(0|[1-9][0-9]*)$/.test(url.slice(root.length))
      ? [{url,caption:chunk.imageCaptions?.[i]}] : []) ?? [];
  const image = images.find(item => item.url === selected);
  if (!images.length) return null;
  return <div className="kb-images">
    {images.map(({url,caption},i) => <button type="button" key={i} onClick={() => setSelected(url)} aria-label={'查看内嵌图 ' + (i+1)}>
      <OriginalImage target={target} embeddedPath={url.slice(4)} mimeType="image/jpeg" label={caption ?? '内嵌图'}/>
      <small>{caption || '查看图片 ' + (i+1)}</small>
    </button>)}
    {image && <Dialog open onOpenChange={open => {if (!open) setSelected(undefined);}}>
      <DialogContent className="kb-modal kb-zoom">
        <header><div><DialogTitle>{target.name} · 内嵌图片</DialogTitle>
          <DialogDescription>{image.caption || locationLabel(chunk)}</DialogDescription></div>
          <Button size="icon" variant="ghost" onClick={() => setSelected(undefined)} aria-label="关闭图片"><X/></Button>
        </header>
        <OriginalImage target={target} embeddedPath={image.url.slice(4)} mimeType="image/jpeg" label={image.caption}/>
      </DialogContent>
    </Dialog>}
  </div>;
}

export function QuestionPairs({chunk}:{chunk:Chunk}) {
  return <>{chunk.faq?.map(({question,answer,evidence},i) => <div className="kb-qa" key={i}>
      <strong><b>问</b>{question}</strong>
      <p><b>答</b>{answer}</p>
      {evidence && <blockquote>依据「{evidence}」</blockquote>}
    </div>)}</>;
}

function ChunkNotes({chunk}:{chunk:Chunk}) {
  if (chunk.enrichmentError) return <p role="alert">当前切片辅助索引生成失败，原文仍可查看。</p>;
  if (!chunk.summary && !chunk.entities?.length && !chunk.faq?.length && !chunk.keywords?.length) return null;
  return <details className="kb-context kb-notes">
    <summary>本切片辅助索引 · 模型生成{chunk.faq?.length ? ' · ' + chunk.faq.length + ' 组问答' : ''}</summary>
    {chunk.summary && <p><b>切片摘要</b> {chunk.summary}</p>}
    {!!chunk.keywords?.length && <p><b>关键词</b> {chunk.keywords.join('、')}</p>}
    {!!chunk.entities?.length && <p><b>实体</b> {chunk.entities.join('、')}</p>}
    {!!chunk.faq?.length && <b>切片问答 · 用户可能会问</b>}
    <QuestionPairs chunk={chunk}/>
  </details>;
}

export function ChunkEditor({target,chunk,chunkRevision,close,saved,field='text'}:{
  target:Target;chunk:Chunk;chunkRevision:string;field?:'text'|'summary'|'faq';close:()=>void;saved:(doc:Doc)=>void;
}) {
  const original = field === 'summary' ? chunk.summary ?? '' : chunk.text;
  const [text,setText] = useState(original);
  const [pairs,setPairs] = useState(() => chunk.faq ?? []);
  const request = useRequest<Doc>();
  const qa = field === 'faq';
  const changed = qa ? JSON.stringify(pairs) !== JSON.stringify(chunk.faq ?? []) : text.trim() !== original.trim();
  const {guard,requestLeave} = useEditorGuard(changed && !request.unknown);
  const leave = () => {if (!request.pending) requestLeave(close);};
  const locked = request.pending || request.unknown;
  const maxLength = field === 'summary' ? 160 : chunk.table ? 1638400 : 5000;
  const disabled = locked || !chunkRevision || !changed || (qa
    ? pairs.some(pair => !pair.question.trim() || !pair.answer.trim())
    : (field === 'text' && !text.trim()) || text.length > maxLength);
  function changePair(index:number,key:'question'|'answer',value:string) {
    setPairs(pairs.map((pair,i) => i === index ? {...pair,[key]:value,evidence:undefined} : pair));
    request.reset();
  }
  return <>
    <Dialog open onOpenChange={open => {if (!open) leave();}}>
      <DialogContent className="kb-modal">
        <DialogTitle>编辑{{text:'切片',summary:'摘要',faq:'QA'}[field]} #{chunk.index+1}</DialogTitle>
        <DialogDescription> {field === 'text' ? '修改正文会清除该切片的手填摘要和问答，并按上传设置重新加工。上传原件保留。'
          : '仅修改当前切片的辅助信息，普通重建会保留修改。从原件重新切片会覆盖手动修改。'}</DialogDescription>
        <form onSubmit={async event => {
          event.preventDefault();
          if (disabled) return;
          const path = docPath(target.baseId,target.documentId) + '/chunks/' + chunk.index + '/edit';
          const value = qa ? pairs.map(pair => ({question:pair.question.trim(),answer:pair.answer.trim(),
            ...(pair.evidence && chunk.text.includes(pair.evidence) && {evidence:pair.evidence})})) : text.trim();
          const result = await request.submit(path,{revision:target.revision,chunkRevision,[field]:value});
          if (result?.id === target.documentId) saved(result);
        }}>
          {qa ? <>
            {pairs.map((pair,i) => <div className="kb-qa-edit" key={i}>
              <div className="kb-controls"><strong>问答 {i+1}</strong><span className="kb-grow"/>
                <Button size="sm" variant="ghost" disabled={locked} onClick={() => setPairs(pairs.filter((_,j) => i !== j))}>移除</Button>
              </div>
              <Input aria-label={'问题 ' + (i+1)} placeholder="可能被问到的问题" value={pair.question} required
                disabled={locked} maxLength={100} onChange={e => changePair(i,'question',e.target.value)}/>
              <Textarea aria-label={'回答 ' + (i+1)} placeholder="根据当前切片回答" value={pair.answer} required
                disabled={locked} maxLength={240} onChange={e => changePair(i,'answer',e.target.value)}/>
            </div>)}
            {pairs.length < 2 && <Button disabled={locked} onClick={() => setPairs([...pairs,{question:'',answer:''}])}>添加问答</Button>}
          </> : <>
            <Textarea aria-label={field === 'summary' ? '切片摘要' : '片段正文'} rows={field === 'summary' ? 5 : 10}
              maxLength={maxLength} required={field === 'text'} disabled={locked}
              value={text} onChange={event => {setText(event.target.value); request.reset();}}/>
            <small>{text.length} / {maxLength}</small>
          </>}
          {!chunkRevision && <p role="alert">未获取到切片版本，暂时无法保存。请更新服务后重新打开。</p>}
          {request.error && <p role="alert">{request.error}</p>}
          <footer><Button disabled={request.pending} onClick={leave}>取消</Button>
            <Button type="submit" variant="default" disabled={disabled} loading={request.pending}>保存并重建</Button>
          </footer>
        </form>
      </DialogContent>
    </Dialog>
    {guard}
  </>;
}

export function Reader({target, catalog, onClose, onEdited, chunkRevision}: Props) {
  const {baseId, documentId, revision, index} = target;
  const [active, select] = useState(index ?? 0);
  const [editing, edit] = useState<{chunk:Chunk;revision:string}>();
  const [analyze, show] = useState(false);
  const [question, setQuestion] = useState('');
  const [skillVersion, setSkillVersion] = useState('');
  const [count, setCount] = useState(1);
  const analysis = useRequest<{output: string; operationId: string}>();
  const running = analysis.pending;
  const {requestLeave, guard} = useEditorGuard(running || (!!question.trim() && !analysis.data));
  const close = () => { if (!running) requestLeave(onClose); };
  const source = useQuery({
    queryKey: [...useScopeKey(), 'document', baseId, documentId, revision, chunkRevision],
    queryFn: ({signal}) => api<Original>(docPath(baseId,documentId), {signal}),
    retry: false, gcTime: 0, refetchOnMount: 'always',
  });
  const raw = source.isSuccess && !source.isFetching && source.data.document.revision === revision &&
    source.data.document.id === documentId && (!chunkRevision || source.data.document.chunkRevision === chunkRevision) ? source.data : undefined;
  const chunks = raw?.chunks ?? [];
  const mimeType = raw?.document.mimeType;
  const hit = chunks.find(c => c.index === active);
  const originalPath = '/api' + docPath(baseId, documentId) + '/original';
  const page = Math.floor(active / 20);
  const current = useRef<HTMLElement>(null);
  useEffect(() => {
    if (hit) current.current?.scrollIntoView?.({block: 'center'});
  }, [hit]);
  const scripts = catalog?.scripts ?? [];
  const versionKey = (s: Catalog['scripts'][number]) => s.id + ':' + s.revision;
  const script = scripts.find(s => versionKey(s) === skillVersion);
  const available = Math.min(10, chunks.length - active);
  const frozen = running || analysis.unknown;
  function pick(n: number) {
    if (n < 0 || n >= chunks.length || running || n === active) return;
    select(n);
    setCount(Math.min(count, chunks.length - n));
    analysis.reset();
  }
  return <>
    <Dialog open onOpenChange={open => {if (!open) close();}}>
      <DialogContent className="kb-modal kb-reader">
        <header>
          <FileText/>
          <div><DialogTitle>{target.name}</DialogTitle>
            <DialogDescription>版本 {revision}{raw && ' · 共 ' + chunks.length + ' 个片段'}{index != null && ' · 命中片段 ' + (index + 1)}</DialogDescription>
          </div>
          <Button size="icon" variant="ghost" disabled={running} onClick={close} aria-label="关闭原文"><X/></Button>
        </header>
        {source.isPending || source.isFetching ? <p role="status">正在读取原文…</p> :
          source.isError ? <p role="alert">{message(source.error)} <Button onClick={() => void source.refetch()}>重新读取</Button></p> :
          !raw || !hit ? <p role="alert">原文版本或引用位置已不可用。</p> :
          <>
            <div className="kb-controls">
              <Button aria-label="上一片段" size="icon" disabled={!active || running} onClick={() => pick(active - 1)}><ChevronLeft/></Button>
              <Select aria-label="跳转片段" value={String(active)} disabled={running} onValueChange={v => pick(Number(v))}>
                {chunks.map(c => <option key={c.index} value={c.index}>{c.index + 1} · {(c.heading || locationLabel(c,target.name)).slice(0,36)}</option>)}
              </Select>
              <Button aria-label="下一片段" size="icon" disabled={active === chunks.length - 1 || running} onClick={() => pick(active + 1)}><ChevronRight/></Button>
              <span className="kb-grow"/>
              {catalog && <Button aria-pressed={analyze} onClick={() => show(!analyze)} disabled={running}><Terminal/>沙箱分析</Button>}
              {hit.imageUrl === originalPath && <ImageLink path={originalPath}/>}
              <Button asChild><a href={originalPath} download={target.name}><Download/>下载原件</a></Button>
            </div>
            {['pending','processing'].includes(raw.document.indexStatus ?? '') &&
              <small role="status">正在加工，完成后自动更新切片和问答。</small>}
            {raw.document.usage && <div className="kb-controls">
              <small>文档加工</small><ModelUsage usage={raw.document.usage}/>
            </div>}
            <div className="kb-scroll" aria-label="文档原文">
              {(mimeType === 'image/png' || mimeType === 'image/jpeg') &&
                <OriginalImage key={documentId + ':' + revision} target={target} mimeType={mimeType}/>}
              {chunks.slice(page * 20, page * 20 + 20).map(c => <article key={c.index}
                ref={c.index === active ? current : null} data-active={c.index === active} data-match={c.index === index}>
                <button type="button" disabled={running} onClick={() => pick(c.index)}>
                  {c.parentText && '子片段 '}#{c.index + 1} · {locationLabel(c,target.name)} {c.index === index && ' · 引用位置'} {c.heading && ' · ' + c.heading}
                </button>
                <Identifier label="切片 ID" id={chunkIdentifier(documentId,c)}/>
                {onEdited && raw.document.chunkRevision && !mimeType?.startsWith('image/') && c.kind !== 'image' &&
                  <Button className="kb-chunk-edit" size="sm" variant="ghost" disabled={running || ['pending','processing'].includes(raw.document.indexStatus ?? '')}
                    aria-label={'编辑片段 ' + (c.index+1)} onClick={() => edit({chunk:c, revision:raw.document.chunkRevision!})}><Pencil/>编辑</Button>}
                {c.kind !== 'image' && <p>{c.text}</p>}
                {c.caption && <p className="kb-caption">图像描述 · {c.caption}</p>}
                {!!c.imageUrls?.length && <EmbeddedImages target={target} chunk={c}/>}
                {c.parentText && <details className="kb-context">
                  <summary>父片段{c.parentIndex != null && ' #' + (c.parentIndex + 1)} · 上下文</summary>
                  <p>{c.parentText}</p>
                </details>}
                <ChunkNotes chunk={c}/>
              </article>)}
            </div>

            {analyze && catalog && <section className="kb-analysis">
              {!catalog.sandboxEnabled ? <p role="status">当前环境未启用沙箱分析。</p> :
                !scripts.length ? <p role="status">暂无已获批准的脚本，请先在 Skills 中准备分析脚本并完成审批。</p> :
                <form onSubmit={e => {
                  e.preventDefault();
                  if (script && !frozen && count <= available && count > 0)
                    void analysis.submit(docPath(baseId, documentId) + '/analyze',
                      {skillId: script.id, revision: script.revision, startIndex: active, count, question: question.trim()});
                }}>
                  <div className="kb-controls">
                    <Select aria-label="分析脚本" disabled={frozen} value={script ? skillVersion : ''}
                      onValueChange={v => { setSkillVersion(v); analysis.reset(); }}>
                      <option value="">选择已审批脚本</option>
                      {scripts.map(s => <option key={s.id} value={versionKey(s)}>{s.name} · v{s.revision}</option>)}
                    </Select>
                    <label>从 #{active + 1} 起，读取
                      <Input type="number" aria-label="读取片段数" min={1} max={available} required disabled={frozen}
                        value={count || ''} onChange={e => { setCount(Number(e.target.value)); analysis.reset(); }}/> 个片段
                    </label>
                    <Button type="submit" variant="default" disabled={frozen || !script} loading={running} loadingLabel="分析中…">运行脚本</Button>
                  </div>
                  {skillVersion && !script && <p role="alert">所选脚本已变更，请重新选择脚本版本。</p>}
                  <Textarea aria-label="分析问题" disabled={frozen} placeholder="填写分析问题（可选）" rows={2} value={question}
                    onChange={e => { setQuestion(e.target.value); analysis.reset(); }} maxLength={1000}/>
                </form>}
              {analysis.error && <p role="alert">{analysis.error}</p>}
              {analysis.data && <div role="status"><strong>分析结果</strong><pre>{analysis.data.output || '脚本未返回文本'}</pre></div>}
            </section>}
          </>}
      </DialogContent>
    </Dialog>
    {editing && onEdited && <ChunkEditor target={target} chunk={editing.chunk} chunkRevision={editing.revision}
      close={() => edit(undefined)} saved={doc => {edit(undefined); onEdited(doc);}}/>}
    {guard}
  </>;
}
