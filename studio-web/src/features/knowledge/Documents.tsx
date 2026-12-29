import { useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { BookOpen, Clock3, Network, Download, FileText, MessagesSquare, Pencil, RotateCw, Search, Trash2 } from 'lucide-react';
import { commitStudioLocation } from '@/router';
import { api } from '@/shared/api/client';
import { Button, Input, StudioQueryError, Tooltip } from '@/shared/ui';
import { Identifier } from './Identifier';
import { DirectoryPagination, defaultPageSize } from '@/shared/ui/DirectoryPagination';
import { DocumentIcon, time } from './KnowledgeItems';
import { formats, prettySize } from './Manage';
import { documentState, IndexStatus, statusLabels } from './Processing';
import { ChunkEditor, EmbeddedImages, QuestionPairs } from './Reader';
import {
  chunkIdentifier, docPath, enhanced, locationLabel, message, processingIssue, useScopeKey,
  type Chunk, type Detail, type Doc, type Original,
} from './api';

import type { OriginalTarget } from './OriginalPreview';

type Props = {
  detail: Detail; selectedId?: string; selectDocument: (id:string) => void;
  read: (target:OriginalTarget) => void; edited: (file:Doc) => void;
  rebuild: (files:Doc[]) => void; remove: (file:Doc) => void;
  upload: () => void;
  dropFiles: (files:FileList) => void;
};

const working = (doc:Doc) => doc.indexStatus === 'pending' || doc.indexStatus === 'processing';
function rebuildable({base,processing}:Detail, doc:Doc) {
  return !!processing && base.canManage && !working(doc) &&
    (!doc.mimeType?.startsWith('image/') || enhanced(processing) && (doc.processing?.multimodal ?? processing.multimodal));
}

function canRebuildSingle(detail:Detail, doc:Doc) {
  return rebuildable(detail,doc) || (doc.mimeType?.startsWith('image/') &&
    detail.base.canManage && !working(doc) && enhanced(detail.processing));
}

export function Documents(props:Props) {
  const {detail, selectedId, selectDocument, upload, rebuild} = props;
  const {base, documents, processing} = detail;
  const [filter, setFilter] = useState('');
  const [status, setStatus] = useState('');
  const [selection, setSelection] = useState<string[]>();
  const query = filter.trim().toLowerCase();
  const shown = documents.filter(d => (!status || documentState(d) === status) &&
    (d.name + ' ' + d.folder).toLowerCase().includes(query));
  const doc = shown.find(d => d.id === selectedId) ?? shown[0];
  const eligible = shown.filter(item => rebuildable(detail,item));
  const chosen = eligible.filter(item => selection?.includes(item.id));

  if (!documents.length) return <div className="studio-empty-inline kb-empty">
    {base.canManage ? <button type="button" className="kb-first-import" aria-label="导入第一份文档"
      onClick={upload} onDragOver={e => e.preventDefault()}
      onDrop={e => {e.preventDefault();props.dropFiles(e.dataTransfer.files);}}>
      <FileText/><strong>点击上传或拖入文件</strong>
      <span>支持 {formats} · 单份上限 50 MiB</span>
    </button> : <><FileText/><h3>还没有文档</h3></>}
  </div>;

  return <div className="kb-workbench">
    <aside className="kb-library-files" aria-label="文档列表">
      <div className="kb-shelf-title">
        <h3>文档列表</h3><small>{shown.length}</small>
        {base.canManage && processing && <Button variant="ghost" size="sm" onClick={() => setSelection(selection ? undefined : [])}>
          {selection ? '取消' : '批量重建'}
        </Button>}
      </div>
      <label className="studio-search-field"><Search/><Input type="search" placeholder="搜索文档或目录"
        aria-label="搜索文件名或目录" value={filter} onChange={e => setFilter(e.target.value)}/></label>
      {processing && <div className="kb-state-filter" role="group" aria-label="加工状态">
        {Object.entries(statusLabels).map(([key,label]) =>
          <button key={key} type="button" aria-pressed={key === status}
            onClick={() => setStatus(key === status ? '' : key)}>{label}</button>)}
      </div>}
      {selection && <div className="kb-multi">
        <label><input type="checkbox" checked={!!eligible.length && chosen.length === eligible.length}
          disabled={!eligible.length} onChange={e => setSelection(e.target.checked ? eligible.map(d => d.id) : [])}/>全选</label>
        <Button size="sm" disabled={!chosen.length} onClick={() => {rebuild(chosen); setSelection(undefined);}}>
          重建所选 ({chosen.length})
        </Button>
      </div>}
      <div className="kb-file-list">
        {shown.map(item => <div className="kb-file-choice" key={item.id} data-current={doc?.id === item.id}>
          {selection && <input type="checkbox" aria-label={'选择 ' + item.name} checked={chosen.includes(item)}
            disabled={!eligible.includes(item)} onChange={e => setSelection(e.target.checked
              ? [...selection, item.id] : selection.filter(id => id !== item.id))}/>}
          <Tooltip content={[(item.folder ? item.folder + ' / ' : '') + item.name,
            item.indexError && processingIssue(item.indexError)].filter(Boolean).join(' · ')}>
            <button className="kb-file" aria-pressed={doc?.id === item.id} onClick={() => selectDocument(item.id)}>
              <DocumentIcon name={item.name}/>
              <span><strong>{item.name}</strong>
                <IndexStatus doc={item} compact/>
              </span>
            </button>
          </Tooltip>
          {!selection && item.indexStatus === 'failed' && canRebuildSingle(detail,item) &&
            <Button size="sm" variant="outline" className="kb-retry" aria-label={'重新加工 ' + item.name}
              onClick={() => rebuild([item])}>重新加工</Button>}
        </div>)}
      </div>
    </aside>
    {doc ? <DocumentBody key={doc.id} {...props} doc={doc}/> :
      <div className="studio-empty-inline kb-empty kb-no-files">
        <Search/><h3>没有匹配的文档</h3>
        <Button onClick={() => {setStatus(''); setFilter('');}}>清除筛选</Button>
      </div>}
  </div>;
}

function DocumentBody({detail,doc,read,edited,remove,rebuild}:Props & {doc:Doc}) {
  const {base} = detail;
  const path = docPath(base.id, doc.id);
  const target = {baseId:base.id, documentId:doc.id, name:doc.name, revision:doc.revision};
  const [filter, setFilter] = useState('');
  const [size, setSize] = useState(defaultPageSize);
  const [index, select] = useState(0);
  const [editing, edit] = useState<{chunk:Chunk; revision:string; field:'text'|'summary'|'faq'}>();
  const source = useQuery({
    queryKey: [...useScopeKey(), 'document', base.id, doc.id, doc.revision, doc.chunkRevision],
    queryFn: ({signal}) => api<Original>(path, {signal}),
    retry: false, gcTime: 0, refetchOnWindowFocus: false,
  });
  const raw = source.data?.document?.id === doc.id && source.data.document.revision === doc.revision &&
    (!doc.chunkRevision || source.data.document.chunkRevision === doc.chunkRevision) &&
    Array.isArray(source.data.chunks) ? source.data : undefined;
  const entities = useMemo(() => {
    const unique = new Map<string,string>();
    for (const chunk of raw?.chunks ?? []) for (const entity of chunk.entities ?? []) {
      const key = entity.normalize('NFKC').trim().toLowerCase();
      if (key && !unique.has(key)) unique.set(key,entity);
    }
    return Array.from(unique.values());
  }, [raw]);
  const chunks = useMemo(() => {
    const query = filter.trim().toLowerCase();
    if (!raw) return [];
    if (!query) return raw.chunks;
    return raw.chunks.filter(c => [chunkIdentifier(doc.id,c),c.heading,c.text,c.caption,c.summary,...(c.times ?? []),...(c.imageCaptions ?? []),
      ...(c.keywords ?? []), ...(c.entities ?? []), ...(c.faq?.flatMap(pair => [pair.question,pair.answer]) ?? [])]
      .some(text => text?.toLowerCase().includes(query)));
  }, [filter,raw,doc.id]);
  const position = Math.max(0, chunks.findIndex(item => item.index === index));
  const current = chunks[position];
  const page = Math.floor(position / size) + 1;
  const start = (page - 1) * size;
  const image = doc.mimeType?.startsWith('image/');
  const canEdit = base.canManage && !image && !working(doc);
  const ready = !!raw && !source.isError;
  const selected = ready ? current : undefined;
  const revision = raw?.document.chunkRevision ?? '';
  const annotate = base.canManage && !working(doc) ? (chunk:Chunk,field:'summary'|'faq') =>
    edit({chunk,revision,field}) : undefined;
  return <>
    <section className="kb-content" aria-label="文档内容">
      <div className="kb-content-head">
        <div className="kb-content-title">
          <Tooltip content={doc.name}><h3 tabIndex={0}>{doc.name}</h3></Tooltip>
          <div className="kb-content-actions">
            {doc.indexStatus==='paused' && <Button variant="outline" onClick={()=>
              commitStudioLocation('/knowledge/tasks?resource='+base.id+'&record='+doc.id)}>查看中断任务</Button>}
            <Tooltip content="下载原件"><Button asChild size="icon" variant="ghost">
              <a href={'/api' + path + '/original'} download={doc.name} aria-label="下载原件"><Download/></a>
            </Button></Tooltip>
            {canRebuildSingle(detail,doc) &&
              <Tooltip content="重建索引或调整加工方式"><Button size="icon" variant="ghost"
              aria-label={'重建索引 ' + doc.name} onClick={() => rebuild([doc])}><RotateCw/></Button></Tooltip>}
            {base.canManage && <Tooltip content="删除文档"><Button size="icon" variant="ghost" className="kb-danger"
              aria-label={'删除 ' + doc.name} onClick={() => remove(doc)}><Trash2/></Button></Tooltip>}
          </div>
        </div>
        <div className="kb-content-info">
          <small>{doc.chunkCount} 个切片</small><small>{prettySize(doc.size)}</small>
          <small>{time(doc.updatedAt)}</small>
          {doc.indexError && <small role="alert">{processingIssue(doc.indexError)}</small>}
          {!!doc.enrichmentFailures && <small role="alert">{doc.enrichmentFailures} 个切片未生成辅助索引</small>}
        </div>
        <div className="kb-content-tools">
          <label className="studio-search-field"><Search/><Input aria-label="搜索文档切片" type="search"
            placeholder="搜索切片 ID、内容或标签" value={filter} onChange={e => {setFilter(e.target.value); select(0);}}/></label>
          <Button onClick={() => read({...target,page:selected?.page})}><BookOpen/>查看原文</Button>
        </div>
      </div>
      <div className="kb-passages" key={[page,size,filter,doc.chunkRevision].join(':')} aria-label="切片列表">
        {source.isPending ? <p className="kb-hint" role="status">正在读取切片…</p> :
          source.isError ? <StudioQueryError error={message(source.error)} busy={source.isFetching} retry={() => void source.refetch()}/> :
          !raw ? <p className="kb-hint" role="status">文档已更新，正在同步切片…</p> :
          !selected ? <div className="studio-empty-inline kb-empty"><Search/><h3>没有匹配的切片</h3>
            {filter && <Button onClick={() => {setFilter(''); select(0);}}>清除搜索</Button>}</div> :
          chunks.slice(start,start + size).map(chunk => {
            const active = chunk.index === selected.index;
            return <article key={chunk.index} data-current={active} className="kb-passage">
              <div className="kb-passage-head">
                <button type="button" aria-pressed={active} onClick={() => select(chunk.index)}>
                  <strong>切片 #{chunk.index + 1}</strong><small>{locationLabel(chunk,doc.name)}</small>
                </button>
                <Identifier label="切片 ID" id={chunkIdentifier(doc.id,chunk)}/>
                {canEdit && <Button size="sm" variant="ghost" aria-label={'编辑切片 ' + (chunk.index+1)}
                  onClick={() => {select(chunk.index); edit({chunk,revision,field:'text'});}}><Pencil/>编辑</Button>}
              </div>
              {image && doc.mimeType ? <button className="kb-passage-text" type="button"
                onClick={() => read(target)}>
                {chunk.caption || '查看原图'}
              </button> : <button type="button" className="kb-passage-text" data-table={chunk.table} onClick={() => select(chunk.index)}
                aria-label={'选择切片 ' + (chunk.index+1)} aria-pressed={active}>
                {(chunk.table || chunk.heading && chunk.heading !== doc.name) &&
                  <strong>{[chunk.table && '表格',chunk.heading !== doc.name && chunk.heading].filter(Boolean).join(' · ')}</strong>}
                {chunk.text}
              </button>}
              {!!chunk.keywords?.length && <div className="kb-terms" aria-label="切片标签">
                {chunk.keywords.map(word => <button key={word} type="button" onClick={() => {select(chunk.index);setFilter(word);}}>{word}</button>)}
              </div>}
              {!!chunk.imageUrls?.length && <EmbeddedImages target={target} chunk={chunk}/>}
              {chunk.parentText && chunk.parentText !== chunk.text && <details className="kb-context">
                <summary>父切片上下文</summary><p>{chunk.parentText}</p>
              </details>}
              {active && <div className="kb-inline-notes">
                <Notes entities={ready ? entities : []} find={word => {setFilter(word);select(0);}} chunk={chunk} doc={doc} detail={detail} annotate={annotate}/>
              </div>}
            </article>;
          })}
      </div>
      {ready && <DirectoryPagination label="切片" total={chunks.length} pageSize={size} page={page}
        onPage={n => select(chunks[(n-1)*size].index)} onPageSize={setSize}/>}
    </section>
    <aside className="kb-side-notes" aria-label="当前切片信息" key={selected?.index}>
      <Notes entities={ready ? entities : []} find={word => {setFilter(word);select(0);}} chunk={selected} doc={doc} detail={detail} annotate={annotate}/>
    </aside>
    {editing && <ChunkEditor target={target} chunk={editing.chunk} chunkRevision={editing.revision} field={editing.field}
      close={() => edit(undefined)} saved={file => {edit(undefined); edited(file);}}/>}
  </>;
}

function Notes({chunk,doc,detail,annotate,entities,find}:Pick<Props,'detail'> & {
  entities:string[]; find:(word:string)=>void; chunk?:Chunk; doc:Doc; annotate?:(chunk:Chunk, field:'summary'|'faq')=>void;
}) {
  const opts = doc.processing?.enrichment ?? detail.processing?.enrichment;
  const action = (field:'summary'|'faq') => chunk && annotate && <Button size="sm" variant="ghost"
    aria-label={field === 'summary' ? '编辑摘要' : '编辑 QA'} onClick={() => annotate(chunk,field)}><Pencil/>编辑</Button>;
  function empty(kind:'faq'|'chunkSummary') {
    const label = kind === 'faq' ? '切片问答' : '切片摘要';
    if (!chunk) return '请选择切片';
    if (working(doc)) return '加工中，完成后自动更新';
    if (doc.indexStatus === 'failed') return '文档加工失败，请重建索引';
    if (!opts?.[kind]) return '本文件未开启' + label + '自动生成';
    if (chunk.enrichmentError) return '这一片的模型输出格式异常，可重建索引。';
    if (doc.indexStatus === 'outdated') return '重建索引后可查看' + label;
    if (doc.mimeType?.startsWith('image/') && !chunk.caption) return '需要先配置图像描述模型';
    return kind === 'faq' ? '本切片暂无可依据原文回答的问题' : '本切片暂无摘要';
  }
  return <>
    <section>
      <header><FileText/><h3>摘要</h3>{action('summary')}{chunk && <small>切片 #{chunk.index+1}</small>}</header>
      {chunk?.summary ? <p>{chunk.summary}</p> : <p className="kb-hint">{empty('chunkSummary')}</p>}
    </section>
    <section>
      <header><MessagesSquare/><h3>QA</h3>{action('faq')}{chunk && <small>{chunk.faq?.length ?? 0} 组问答</small>}</header>
      {chunk?.faq?.length ? <QuestionPairs chunk={chunk}/> : <p className="kb-hint">{empty('faq')}</p>}
    </section>
    <section>
      <header><Network/><h3>实体</h3><small>全文 {entities.length} 个</small></header>
      {chunk?.entities?.length ? <div className="kb-terms" aria-label="当前切片实体">
        {chunk.entities.map(word => <button type="button" key={word} onClick={() => find(word)}>{word}</button>)}
      </div> : <p className="kb-hint">{!chunk ? '请选择切片' : opts?.entities ? '本切片暂无实体' : '未开启实体提取'}</p>}
      {!!entities.length && <details className="kb-context">
        <summary>全部实体</summary>
        <div className="kb-terms">{entities.map(word =>
          <button type="button" key={word} onClick={() => find(word)}>{word}</button>)}</div>
      </details>}
    </section>
    {(opts?.times || !!chunk?.times?.length) && <section>
      <header><Clock3/><h3>时间</h3><small>{chunk?.times?.length ?? 0} 项</small></header>
      {chunk?.times?.length ? <div className="kb-terms">{chunk.times.map(word =>
        <button type="button" key={word} onClick={() => find(word)}>{word}</button>)}</div>
        : <p className="kb-hint">{chunk ? '本切片暂无时间信息' : '请选择切片'}</p>}
    </section>}
  </>;
}
