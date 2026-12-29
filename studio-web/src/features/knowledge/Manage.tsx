import { queryVision, withChoices, keyOf, image, fileKind, LibraryModels, type ModelChoices, fileDraft, fileSettings, UploadProcessing, type FileDraft } from './UploadProcessing';
import { useEffect, useRef, useState } from 'react';
import { ArrowLeft, Building2, FileText, Folder, UploadCloud, X } from 'lucide-react';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle, Input, Textarea } from '@/shared/ui';
import { useEditorGuard } from '@/features/studio/useNavigationGuard';
import {
  autoQueryPolicy, bases, basePath, chunkModes, docPath, enhanced, locationLabel, maintenance, defaultRetrieval, scopeLabel, useDetail, useRequest,
  type Base, type Detail, type Doc, type Preview,
} from './api';

type Modal = {onClose: () => void};
export const prettySize = (size: number) => size < 1024 ? size + ' B' :
  size < 1048576 ? (size / 1024).toFixed(1) + ' KiB' : (size / 1048576).toFixed(1) + ' MiB';

export function BaseDialog({base, onClose, onSuccess}: Modal & {
  base?: Base; onSuccess: (base: Base) => void;
}) {
  // Polling may replace base while the user is typing. Never silently advance the draft's revision.
  const [initial] = useState(base);
  const [name, setName] = useState(initial?.name ?? '');
  const [description, setDescription] = useState(initial?.description ?? '');
  const [knowledgeId, setKnowledgeId] = useState('');
  const [visibility, setVisibility] = useState(initial?.visibility ?? 'tenant');
  const customId = knowledgeId.trim();
  const save = useRequest<Base>();
  const changed = name.trim() !== (initial?.name ?? '') || description.trim() !== (initial?.description ?? '') || !!customId || visibility !== (initial?.visibility ?? 'tenant');
  const revision = initial?.editRevision ?? initial?.revision;
  const stale = initial && (initial.id !== base?.id || revision !== (base.editRevision ?? base.revision) || !base.canManage);
  const {guard, requestLeave} = useEditorGuard(!save.unknown && changed);
  const locked = save.pending || save.unknown;
  const disabled = locked || !name.trim() || !changed || stale;
  const close = () => { if (!save.pending) requestLeave(onClose); };
  return <>
    <Dialog open onOpenChange={open => { if (!open) close(); }}>
      <DialogContent className="kb-modal">
        <header><div><DialogTitle>{initial ? '编辑知识库' : '新建知识库'}</DialogTitle>
          <DialogDescription>{initial ? '可见范围沿用创建时的设置。' : maintenance}</DialogDescription></div>
          <Button size="icon" aria-label="关闭" variant="ghost" onClick={close} disabled={save.pending}><X/></Button>
        </header>
        <form onSubmit={async e => {
          e.preventDefault();
          if (disabled) return;
          const fields = {name:name.trim(), description:description.trim()};
          const result = initial
            ? await save.submit(basePath(initial.id) + '/edit', {...fields, revision})
            : await save.submit(bases, {...fields, visibility, ...(customId && {knowledgeId:customId})});
          if (result) onSuccess(result);
        }}>
          <label>知识库名称<Input autoFocus aria-label="知识库名称" required maxLength={80} placeholder="例如，售后政策"
            disabled={locked} value={name} onChange={e => {setName(e.target.value); save.reset();}}/></label>
          <label>知识库 ID<Input aria-label="知识库 ID" maxLength={80} placeholder="留空时自动生成"
            disabled={locked} readOnly={!!initial} value={initial ? initial.knowledgeId || initial.id : knowledgeId}
            onChange={e => {setKnowledgeId(e.target.value); save.reset();}}/></label>
          <label>描述<Textarea aria-label="描述" maxLength={500} placeholder="这份资料适用于哪些问题？" rows={3}
            disabled={locked} value={description} onChange={e => {setDescription(e.target.value); save.reset();}}/></label>
          <fieldset className="kb-visibility" disabled={locked || !!initial}>
            <legend>可见范围</legend>
            <div>
              {(['workspace','tenant'] as const).map(option =>
                <label key={option} data-selected={visibility === option}>
                  {option === 'workspace' ? <Folder/> : <Building2/>}
                  {scopeLabel({visibility:option})}
                  <input type="radio" name="knowledge-visibility" value={option} checked={visibility === option}
                    onChange={() => {setVisibility(option); save.reset();}}/>
                </label>)}
            </div>
          </fieldset>
          {save.error ? <p role="alert">{save.error}</p> : stale && <p role="alert">知识库已变更，请先复制当前修改，关闭后重新打开核对。</p>}
          <footer><Button onClick={close} disabled={save.pending}>取消</Button>
            <Button type="submit" variant="default" disabled={disabled}
              loading={save.pending} loadingLabel={initial ? '正在保存…' : '正在创建…'}>{initial ? '保存' : '创建'}</Button></footer>
        </form>
      </DialogContent>
    </Dialog>
    {guard}
  </>;
}

export const accept = '.txt,.md,.markdown,.csv,.pdf,.doc,.docx,.xls,.xlsx,.ppt,.pptx,.png,.jpg,.jpeg';
export const formats = 'TXT、Markdown、CSV、PDF（含扫描件）、Word、Excel、PowerPoint、PNG、JPEG';
export function mergeFiles(previous:File[], selection:FileList) {
  const key = (file:File) => JSON.stringify([file.name,file.size,file.lastModified]);
  const seen = new Set(previous.map(key));
  const next = [...previous];
  for (const file of selection) {
    const id = key(file);
    if (!seen.has(id)) {seen.add(id); next.push(file);}
  }
  return next;
}
export function fileProblem(file: Pick<File, 'name'|'size'>) {
  if (!accept.split(',').some(ext => file.name.toLowerCase().endsWith(ext))) return '文件格式不支持';
  if (file.name.length > 150) return '文件名超过 150 个字符';
  if (!file.size || file.size > 50 * 1024 * 1024) return '文件为空或超过 50 MiB';
  return '';
}

function ImagePreview({file}:{file:File}) {
  const [url,show] = useState('');
  useEffect(() => {
    const src = URL.createObjectURL(file);
    show(src);
    return () => URL.revokeObjectURL(src);
  },[file]);
  return url ? <img src={url} alt={file.name}/> : null;
}

export function UploadPage({base,detail,initialFiles,initialFolder = '',onClose,onSuccess}: {
  base: Base; detail:Detail; initialFiles:File[]; initialFolder?:string; onClose:(completed:boolean)=>void; onSuccess:(folder:string,doc:Doc)=>void;
}) {
  const query = useDetail(base.id,false);
  const saved = detail.processing;
  const [choices,choose] = useState<ModelChoices>({});
  const processing = withChoices(saved,choices);
  const updateModels = !!processing?.embedding && (!enhanced(saved) ||
    keyOf(processing.embedding) !== keyOf(saved?.embedding) || keyOf(processing.rerank) !== keyOf(saved?.rerank) ||
    (choices.rerank !== undefined && (saved?.retrieval?.fusion !== processing.retrieval?.fusion ||
      saved?.retrieval?.mode !== processing.retrieval?.mode)));
  const init = useRequest<{saved:boolean}>();
  const [syncError,setSyncError] = useState('');
  const [folder, setFolder] = useState(initialFolder);
  const [drafts,setDrafts] = useState(() => new Map<File,FileDraft>(initialFiles.map(file => [file,fileDraft(file,processing)])));
  const [selected,select] = useState<File>();
  const [revision,pin] = useState(processing?.revision);
  const [refreshing,setRefreshing] = useState(false);
  async function syncProcessing() {
    setRefreshing(true);
    invalidate();
    try {
      const updated = await query.refetch();
      if (updated.isSuccess) {pin(updated.data.processing?.revision); setSyncError(""); init.reset(); choose({});}
    } finally {
      setRefreshing(false);
    }
  }
  const [files, setFiles] = useState(initialFiles);
  const [progress, setProgress] = useState('');
  const stop = useRef(false);
  const [pausing,pause] = useState(false);
  useEffect(() => () => {stop.current = true;},[]);
  const [batchError,batchFailed] = useState('');
  const request = useRequest<Doc>();
  const [sample,setSample] = useState<File>();
  const [counts,setCounts] = useState(new Map<File,number>());
  const [counting,setCounting] = useState('');
  function invalidate(file?:File) {
    setCounts(previous => {const next = new Map(previous); if (file) next.delete(file); else next.clear(); return next;});
    setSample(undefined);
    preview.reset();
  }
  const preview = useRequest<Preview>();
  const {guard, requestLeave} = useEditorGuard(!request.unknown && !!(files.length || folder !== initialFolder || Object.keys(choices).length));
  const busy = !!progress || !!counting || refreshing;
  const locked = busy || preview.pending || request.unknown || init.unknown || !base.canManage;
  const active = selected && files.includes(selected) ? selected : files[0];
  const get = (file:File) => drafts.get(file) ?? fileDraft(file,processing);
  const settings = (file:File) => fileSettings(file,get(file),processing);
  // The first visual document can enable image queries in an existing text library.
  // A later file may use its own captioner without changing the library query model.
  const firstVision = !saved?.multimodal && processing?.embedding && processing.canConfigure
    ? files.map(f => get(f)).find(d => d.multimodal && d.vision)?.vision : undefined;
  const vision = saved?.vision ?? (firstVision ? processing?.models.find(m => m.vision && keyOf(m) === firstVision)
    : processing?.embedding && processing.canConfigure && updateModels ? queryVision(processing) : undefined);
  const configure = updateModels || !!(vision && !saved?.vision);
  const inFlight = (d:Detail) => d.documents.filter(doc =>
    doc.indexStatus === 'pending' || doc.indexStatus === 'processing').length;
  const waitingForJobs = configure && inFlight(detail) > 0;
  const stale = !!(files.length || Object.keys(choices).length) && (!!syncError || revision !== processing?.revision);
  const overCapacity = !busy && files.length + detail.documents.length > 256;
  const invalidMode = stale || files.some(f => !settings(f).plan);
  const counted = files.filter(f => counts.has(f));
  const total = counted.reduce((n,f) => n + counts.get(f)!,0);
  const combined = files.every(file => get(file).vector.strategy === 'combined' && (!image(file) || get(file).multimodal));
  function splitLabel(file:File) {
    const {chunking:config,parentChild} = get(file);
    const kind = fileKind(file);
    if (kind === 'image') return '图片切片';
    if (kind === 'excel' || kind === 'csv') return config.tableMode === 'whole' ? '保留整表'
      : !config.grouped ? '按行切分' : '每 ' + config.rowsPerChunk + ' 行切分';
    if (kind === 'slides') return '按幻灯片切分';
    return parentChild ? '父子切片' : chunkModes[config.mode];
  }
  const similar = active ? files.filter(f => fileKind(f) === fileKind(active)) : [];
  function applyToSimilar() {
    if (!active || locked) return;
    const next = new Map(drafts);
    for (const f of similar) next.set(f,get(active));
    setDrafts(next);
    setCounts(previous => new Map([...previous].filter(([file]) => file === active || !similar.includes(file))));
  }
  function focus(file:File) {select(file); setSample(undefined); preview.reset();}
  const close = () => { if (!busy) requestLeave(() => onClose(false)); };
  const invalid = files.some(file => fileProblem(file));
  // Keep only the current preview and the per-file counts. Read large batches sequentially.
  async function showPreview(file:File) {
    const plan = settings(file).plan;
    if (locked || stale || !plan || fileProblem(file)) return;
    if (updateModels && plan.chunking.mode === 'semantic' && !plan.segmentation) plan.segmentation = processing?.embedding;
    setSample(file);
    const result = await preview.upload(basePath(base.id) + '/preview', file, folder, plan, 'preview', revision);
    if (result) setCounts(previous => new Map(previous).set(file,result.chunkCount));
    return result;
  }
  async function countAll() {
    if (locked || invalid || invalidMode) return;
    stop.current = false;
    const pending = files.filter(file => !counts.has(file));
    if (active && pending.includes(active)) pending.push(...pending.splice(pending.indexOf(active),1));
    for (let i=0; i<pending.length; i++) {
      const file = pending[i];
      setCounting((i+1) + ' / ' + pending.length);
      const result = await showPreview(file);
      if (stop.current) {setSample(undefined); break;}
      if (!result) {select(file); setCounting(''); return;}
    }
    if (active && !pending.includes(active)) setSample(undefined);
    setCounting('');
  }
  function append(selected:FileList | null) {
    if (locked || !selected?.length) return;
    const next = mergeFiles(files,selected);
    if (!files.length && !Object.keys(choices).length) pin(processing?.revision);
    setDrafts(previous => new Map(next.map(f => [f,previous.get(f) ?? fileDraft(f,processing)])));
    setFiles(next);
    request.reset();
  }
  async function importFiles() {
    if (!files.length || locked || invalid || invalidMode || overCapacity || waitingForJobs) return;
    setSample(undefined);
    stop.current = false;
    pause(false);
    batchFailed('');
    let currentRevision = revision;
    if (configure && processing) {
      setProgress('配置模型');
      const {queryRewrite,queryExpand,queryDecompose,semanticConfirm,queryPolicy:policy} = processing.enrichment ?? {};
      const queryPolicy = policy?.rewrite === 'auto' && policy.expand === 'auto' ? {...autoQueryPolicy,...policy} : policy;
      const retrieval = {...defaultRetrieval,mode:'hybrid',fusion:'rrf',...processing.retrieval};
      if (processing.rerank) retrieval.fusion = 'weighted';
      if (!processing.rerank) retrieval.rerankMin = 0;
      const result = await init.submit(basePath(base.id) + '/processing', {
        revision, embedding:processing.embedding, rerank:processing.rerank,
        vision:vision && {id:vision.id,version:vision.version},
        multimodal:!!vision || !!processing.nativeImage, shareWithTenant:true,
        elastic:processing.elasticConfigured, parentChild:processing.parentChild, retrieval,
        generation:processing.generation,enrichment:{queryRewrite,queryExpand,queryDecompose,semanticConfirm,queryPolicy},
      });
      if (!result?.saved) {setProgress(''); return;}
      const updated = await query.refetch();
      const fresh = updated.isSuccess && updated.data.processing;
      if (!fresh || !updated.data?.base.canManage || !enhanced(fresh) || fresh.revision !== String(Number(revision) + 1) ||
          keyOf(fresh.embedding) !== keyOf(processing.embedding) || keyOf(fresh.rerank) !== keyOf(processing.rerank) ||
          keyOf(fresh.vision) !== keyOf(vision)) {
        setSyncError('请重新核对已保存的检索模型。');
        setProgress('');
        return;
      }
      currentRevision = fresh.revision;
      pin(currentRevision);
      choose({});
    }
    // Do not fill the worker queue with an entire directory. The browser holds File
    // references only. Refresh the active revision before releasing the next window.
    let queued = inFlight(detail);
    for (let i = 0; i < files.length; i++) {
      const file = files[i];
      while (queued >= 6 && !stop.current) {
        setProgress('等待加工空位 · ' + i + ' / ' + files.length);
        const state = await query.refetch();
        if (!state.isSuccess || !state.data.base.canManage || currentRevision !== state.data.processing?.revision) {
          batchFailed('知识库或加工队列已变更，未导入文件已保留。');
          setProgress('');
          return;
        }
        queued = inFlight(state.data);
        if (queued >= 6) await new Promise(resolve => setTimeout(resolve,3000));
      }
      if (stop.current) {pause(false); setProgress(''); return;}
      setProgress((i + 1) + ' / ' + files.length);
      const result = await request.upload(basePath(base.id) + '/documents', file, folder, settings(file).plan, 'POST', currentRevision);
      if (!result) { focus(file); setProgress(''); pause(false); return; }
      if (result.indexStatus === 'pending' || result.indexStatus === 'processing') queued++;
      select(previous => previous === file ? undefined : previous);
      setFiles(files.slice(i + 1));
      setDrafts(previous => {const next = new Map(previous); next.delete(file); return next;});
      setCounts(previous => {const next = new Map(previous); next.delete(file); return next;});
      if (i + 1 === files.length || stop.current) onSuccess(result.folder, result);
    }
    onClose(true);
  }
  return <>
    <section className="kb-space kb-import" aria-label="导入文档">
        <header className="kb-top">
          <Button size="icon" variant="ghost" onClick={close} disabled={busy} aria-label="返回"><ArrowLeft/></Button>
          <h2>导入文档</h2><small title={base.name}>{base.name}</small>
        </header>
        <form onSubmit={e => {e.preventDefault(); void importFiles();}}>
          <div className="kb-upload-layout" data-empty={!active}>
          <div className="kb-upload-files">
          <strong>文档列表 · {files.length}</strong>
          {!!counted.length && <small aria-live="polite">{counted.length === files.length
            ? '共 ' + total + ' 个切片' + (combined && enhanced(processing) ? ' · 预计 ' + total + ' 个向量' : '')
            : '已统计 ' + counted.length + ' 份，共 ' + total + ' 个切片'}</small>}
          <Input aria-label="文档目录" disabled={locked} placeholder="默认根目录" value={folder} maxLength={180}
            onChange={e => {setFolder(e.target.value); setSample(undefined);}}/>
          <label className="kb-drop" onDragOver={e => e.preventDefault()} onDrop={e => {
            e.preventDefault();
            append(e.dataTransfer.files);
          }}><UploadCloud/><strong>{files.length ? '继续选择或拖入文件' : '点击选择或拖入文件'}</strong>
            <small>{formats} · 单份上限 50 MiB</small>
            <input type="file" accept={accept} multiple aria-label="导入文档文件" disabled={locked} onChange={e => {
              append(e.target.files); e.target.value='';
            }}/>
          </label>
          {!!files.length && <ul className="kb-plan-files">{files.map((f,i) => {
            const error = fileProblem(f) || settings(f).error;
            return <li key={i} data-current={f === active}>
              <button type="button" title={f.name} disabled={locked} aria-pressed={f === active} onClick={() => focus(f)}>
                <FileText/><span><strong>{f.name}</strong><small role={error ? 'alert' : undefined}>
                  {error || prettySize(f.size) + ' · ' + splitLabel(f)}
                </small>{counts.has(f) && <small>{counts.get(f)} 个切片</small>}</span>
              </button>
              <Button variant="ghost" size="icon" aria-label={'移除 ' + f.name} disabled={locked} onClick={() => {
                if (selected === f) select(undefined);
                setFiles(files.filter(other => other !== f)); invalidate(f);
                setDrafts(previous => {const next = new Map(previous); next.delete(f); return next;}); request.reset();
              }}><X/></Button>
            </li>;
          })}</ul>}
          </div>
          <div className="kb-upload-options">
            {active && <div className="kb-controls"><strong title={active.name}>{active.name}</strong>
              {similar.length > 1 && <Button variant="ghost" size="sm" disabled={locked || !settings(active).plan}
                onClick={applyToSimilar}>应用到同类文件 ({similar.length})</Button>}
            </div>}
            {processing && <LibraryModels processing={processing} locked={locked || stale} change={choice => {
              if (!files.length) pin(saved?.revision);
              const next = {...choices,...choice};
              const updated = withChoices(saved,next);
              if (!enhanced(processing) && enhanced(updated)) {
                setDrafts(new Map(files.map(file => {
                  const {generation,vision,multimodal} = fileDraft(file,updated);
                  return [file,{...get(file),generation,vision,multimodal}];
                })));
              }
              choose(next);
              invalidate(); init.reset();
            }}/>}
            {updateModels && base.documentCount > 0 && keyOf(processing?.embedding) !== keyOf(saved?.embedding) &&
              <small>更换向量模型后，需要重建本库已有文档的索引。</small>}
            {active && <UploadProcessing file={active} p={processing} draft={get(active)} locked={locked} change={draft => {
              setDrafts(new Map(drafts).set(active,draft)); invalidate(active); request.reset();
            }}/>}
          </div>
          {active && <section className="kb-preview" aria-label="上传前预览" aria-busy={preview.pending}>
            <div className="kb-controls">
              <strong>切片预览</strong>
              <Button size="sm" variant="outline" disabled={locked || !!fileProblem(active) || stale || !settings(active).plan}
                onClick={() => showPreview(active)}>预览切片</Button>
            </div>
            {!fileProblem(active) && /\.(png|jpe?g)$/i.test(active.name) && <ImagePreview file={active}/>}
            {counting && <p role="status">正在统计 {counting}</p>}
            {!sample && !image(active) && <p>预览当前文件的切片和原文位置</p>}
            {sample === active && <>
            {preview.pending && <p role="status">正在预览切片…</p>}
            {preview.error && <p role="alert">{preview.error}</p>}
            {preview.data && <>
              <small>{splitLabel(active)}
                {' · 共 ' + preview.data.chunkCount + ' 个片段，展示前 ' + preview.data.chunks.length + ' 个'}</small>
              <p>{preview.data.chunkMode === 'semantic' ? '已按语义切片模型分组。' : ''}仅预览切片，不写入知识库。</p>
              {preview.data.chunks.map(chunk => <article key={chunk.index}>
                <small>#{chunk.index+1}{chunk.table && ' · 表格'} · {locationLabel(chunk,active.name)} {chunk.heading}</small>
                <p data-table={chunk.table}>{chunk.text || chunk.caption || '图片'}</p>
                {chunk.parentText && <details className="kb-context">
                  <summary>父切片 #{(chunk.parentIndex ?? 0) + 1}</summary><p>{chunk.parentText}</p>
                </details>}
              </article>)}
            </>}
            </>}
          </section>}
          </div>
          {stale && !busy && <p role="alert">{syncError || '检索配置已更新，原文件选择已保留。'}
            <Button disabled={locked} onClick={() => void syncProcessing()}>使用最新配置</Button></p>}
          {waitingForJobs && !busy && <p role="status">当前文档加工完成后可更新检索模型并导入。</p>}
          {overCapacity && <p role="alert">本库还可导入 {Math.max(0,256-detail.documents.length)} 份文档，本次选择了 {files.length} 份。</p>}
          {batchError && <p role="alert">{batchError}</p>}
          {init.error && <p role="alert">{init.error}</p>}
          {request.error && <p role="alert">{request.error} 请核对列表中尚未导入的文档。</p>}
          <footer>
            {files.length > 1 && counted.length < files.length && <Button size="sm" variant="ghost"
              disabled={locked || invalid || invalidMode} onClick={() => void countAll()}>统计全部切片</Button>}
            {counting ? <Button onClick={() => {stop.current = true;preview.cancelRead();}}>停止统计</Button>
              : progress ? <Button disabled={pausing} onClick={() => {stop.current = true;pause(true);}}>{pausing ? '正在暂停…' : '暂停导入'}</Button>
              : <Button onClick={close} disabled={busy}>取消</Button>}
            <Button variant="default" type="submit" disabled={locked || !files.length || invalid || invalidMode || overCapacity || waitingForJobs}
              loading={!!progress} loadingLabel={'导入中 ' + progress}>开始导入</Button></footer>
        </form>
    </section>
    {guard}
  </>;
}

export function DeleteDialog({base, doc, onClose, onSuccess}: Modal & {
  base: Base; doc?: Doc; onSuccess: () => void;
}) {
  const request = useRequest<{deleted:boolean}>();
  const kind = doc ? '文档' : '知识库';
  return <Dialog open onOpenChange={open => {if (!open && !request.pending) onClose();}}>
    <DialogContent className="kb-modal">
      <DialogTitle>删除{kind}？</DialogTitle>
      <DialogDescription>将删除「{doc?.name || base.name}」{!doc && '及库内文档'}，已挂载的智能体将无法再检索这些内容。历史引用也可能无法打开。</DialogDescription>
      {request.error && <p role="alert">{request.error}</p>}
      <footer><Button onClick={onClose} disabled={request.pending}>取消</Button>
        <Button className="kb-remove" disabled={request.pending || request.unknown} loading={request.pending} loadingLabel="删除中…" onClick={async () => {
          const result = await request.submit(doc ? docPath(base.id,doc.id) : basePath(base.id), undefined, 'DELETE');
          if (result?.deleted) onSuccess();
        }}>确认删除</Button></footer>
    </DialogContent>
  </Dialog>;
}
