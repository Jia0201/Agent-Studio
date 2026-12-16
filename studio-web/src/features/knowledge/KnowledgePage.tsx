import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { ArrowLeft, BookOpenText, ChevronRight, FileText, Folder, FolderOpen, Plus, RefreshCw, Search, Trash2, Upload } from 'lucide-react';
import { api } from '@/shared/api/client';
import { Button, Input, Select } from '@/shared/ui';
import { ResourceDirectory } from '@/features/resources/ResourceDirectory';
import { useResourceLocation } from '@/features/resources/lib/useResourceLocation';
import { basePath, locationLabel, message, useCatalog, useRequest, useScopeKey, type Base, type Catalog, type Detail, type Doc, type Result } from './api';
import { Reader, type Target } from './Reader';
import { CreateDialog, DeleteDialog, prettySize, UploadDialog } from './Manage';
import './knowledge.css';

function time(value: number) {
  return new Date(value).toLocaleString('zh-CN', {month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit'});
}
export default function KnowledgePage() {
  const route = useResourceLocation();
  const catalog = useCatalog(true);
  const scope = useScopeKey();
  const client = useQueryClient();
  const [create, creating] = useState(false);
  const [view, setView] = useState<'cards'|'list'>('cards');
  const [search, setSearch] = useState('');
  const refresh = () => { void client.invalidateQueries({queryKey:scope}); };
  if (route.id) return <Workspace key={route.id} id={route.id} catalog={catalog.isSuccess ? catalog.data : undefined}
    back={() => route.change({resource:null})} refresh={refresh}/>;

  const items = (catalog.data?.items ?? []).filter(item =>
    (item.name + ' ' + item.description).toLowerCase().includes(search.toLowerCase().trim()));
  const size = route.pageSize;
  const page = Math.min(route.page, Math.max(1, Math.ceil(items.length / size)));
  return <div className="rw-workspace kb-directory">
    <ResourceDirectory label="知识库" view={view} onView={setView} search={search} onSearch={q => {
      setSearch(q);
      if (route.page > 1) route.change({page:null},true);
    }} total={items.length} page={page} pageSize={size}
      onPage={n => route.change({page:String(n)})} onPageSize={n => route.change({pageSize:String(n),page:null})}
      loading={catalog.isPending} error={catalog.error ? message(catalog.error) : undefined} onRetry={refresh}
      onOpen={id => route.change({resource:id})}
      items={items.slice((page - 1) * size, page * size).map(b => ({
        id:b.id, name:b.name, description:b.description, status:b.canManage ? '可管理' : '只读',
        icon:<BookOpenText/>, subtitle:b.documentCount + ' 份文档 · 混合检索',
        scope:'全租户可读', facts:'更新于 ' + time(b.updatedAt),
      }))}
      columns={[
        {label:'文档与检索',render:item => item.subtitle},
        {label:'可见范围',render:item => item.scope},
        {label:'权限',render:item => item.status},
        {label:'更新时间',render:item => item.facts},
      ]}
      actions={<>
        <Button size="icon" aria-label="刷新知识库" disabled={catalog.isFetching} onClick={refresh}><RefreshCw/></Button>
        <Button variant="default" disabled={!catalog.isSuccess} onClick={() => creating(true)}><Plus/>新建知识库</Button>
      </>}/>
    {create && catalog.data && <CreateDialog onClose={() => creating(false)} onSuccess={b => {
      creating(false); refresh(); route.change({resource:b.id}, true);
    }}/>}
  </div>;
}

function Workspace({id,catalog,back,refresh}: {id:string; catalog?:Catalog; back:()=>void; refresh:()=>void}) {
  const detail = useQuery({
    queryKey:[...useScopeKey(), 'base', id], queryFn:({signal}) => api<Detail>(basePath(id), {signal}),
    refetchInterval:5000, retry:false, gcTime:0,
  });
  const [tab, setTab] = useState<'documents'|'search'>('documents');
  const [target, setTarget] = useState<Target>();
  const [remove, setRemove] = useState<Doc|'base'>();
  const [upload, importing] = useState(false);
  const [folder, selectFolder] = useState<string>();
  const [filter, setFilter] = useState('');
  const goBack = <Button variant="ghost" onClick={back}><ArrowLeft/>知识库</Button>;
  if (detail.isPending || detail.isError) return <div className="rw-state" role={detail.isError ? 'alert' : 'status'}>
    {detail.isPending ? '正在读取文档…' : message(detail.error)}
    {detail.isError && <Button onClick={refresh}>重新读取</Button>}{goBack}
  </div>;
  const {base, documents} = detail.data;
  const folders = [...new Set(documents.map(d => d.folder))].sort((a,b) => a.localeCompare(b,'zh-CN'));
  const current = folders.includes(folder ?? '') ? folder : undefined;
  const shown = documents.filter(d => (current === undefined || d.folder === current) &&
    (d.name + ' ' + d.folder).toLowerCase().includes(filter.trim().toLowerCase()));
  const active = target && documents.some(d => d.id === target.documentId && d.revision === target.revision);
  return <section className="kb-space">
    <header className="kb-top">
      {goBack}<ChevronRight/>
      <div className="kb-title"><h2 title={base.name}>{base.name}</h2>
        <small>全租户可读 · {base.canManage ? '可管理' : '只读'} · 混合检索</small>
      </div>
      <div className="kb-controls">
        <Button size="icon" aria-label="刷新文档" disabled={detail.isFetching} onClick={refresh}><RefreshCw/></Button>
        {base.canManage && <>
          <Button size="icon" aria-label="删除知识库" onClick={() => setRemove('base')}><Trash2/></Button>
          <Button variant="default" onClick={() => importing(true)}><Upload/>导入文档</Button>
        </>}
      </div>
    </header>
    <nav className="kb-tabs" aria-label="知识库功能">
      <button aria-pressed={tab === 'documents'} onClick={() => setTab('documents')}>文档 <small>{documents.length}</small></button>
      <button aria-pressed={tab === 'search'} onClick={() => setTab('search')}>检索测试</button>
      <span className="kb-grow"/>
      <small>自动刷新 · {time(detail.dataUpdatedAt)}</small>
    </nav>
    {tab === 'documents' ? <div className="kb-documents">
      <aside aria-label="文档目录">
        <h3>目录</h3>
        <button aria-pressed={current == null} onClick={() => selectFolder(undefined)}><FolderOpen/>全部文档<span>{documents.length}</span></button>
        {folders.map(f => <button title={f || '根目录'} key={f} aria-pressed={current === f} onClick={() => selectFolder(f)}>
          <Folder/><strong>{f || '根目录'}</strong><span>{documents.filter(d => d.folder === f).length}</span></button>)}
      </aside>
      <div className="kb-main">
        {base.description && <p className="kb-description">{base.description}</p>}
        <div className="kb-controls">
          <label className="rw-search"><Search/><Input type="search" placeholder="搜索文件名或目录" aria-label="搜索文件名或目录"
            value={filter} onChange={e => setFilter(e.target.value)}/></label>
          <span className="kb-grow"/><small>{shown.length} 份文档 · {shown.reduce((n,d) => n + d.chunkCount,0)} 个片段</small>
        </div>
        {!shown.length ? <div className="kb-state">
          <FileText/><h3>{documents.length ? '没有匹配的文档' : '还没有文档'}</h3>
          {documents.length ? <Button onClick={() => {setFilter('');selectFolder(undefined);}}>清除筛选</Button> :
            base.canManage && <p>导入 TXT、Markdown、CSV、文字型 PDF 或 DOCX 后，即可查看内容和测试检索。</p>}
        </div> :
          <div className="kb-rows">
            <div className="kb-row kb-heading"><span>文档</span><span>片段数</span><span>大小</span><span>更新时间</span><span/></div>
            {shown.map(d => <div className="kb-row" key={d.id}>
              <button className="kb-file" onClick={() => setTarget({baseId:id, documentId:d.id, name:d.name, revision:d.revision})}>
                <FileText/><span><strong>{d.name}</strong><small>{d.folder || '根目录'} · v{d.revision}</small></span>
              </button>
              <span>{d.chunkCount}</span><span>{prettySize(d.size)}</span><span>{time(d.updatedAt)}</span>
              {base.canManage && <Button variant="ghost" size="icon" aria-label={'删除 ' + d.name} onClick={() => setRemove(d)}><Trash2/></Button>}
            </div>)}
          </div>}
      </div>
    </div> : <SearchTab base={base} documents={documents} read={setTarget}/>}
    {upload && base.canManage && <UploadDialog base={base} initialFolder={current ?? ''} onClose={() => importing(false)}
      onSuccess={folder => {selectFolder(folder); setFilter('');setTab('documents');refresh();}}/>}
    {remove && base.canManage && <DeleteDialog base={base} doc={remove === 'base' ? undefined : remove} onClose={() => setRemove(undefined)}
      onSuccess={() => {setRemove(undefined); if (remove === 'base') back();refresh();}}/>}
    {target && active && <Reader target={target} catalog={catalog} onClose={() => setTarget(undefined)}/>}
    {target && !active && <p role="alert">文档已不可用。<Button onClick={() => setTarget(undefined)}>关闭</Button></p>}
  </section>;
}

function SearchTab({base, documents, read}: {base:Base; documents:Doc[]; read:(t:Target)=>void}) {
  const [query, setQuery] = useState('');
  const [mode, setMode] = useState('hybrid');
  const [limit, setLimit] = useState(5);
  const request = useRequest<Result>();
  const {pending, data, error} = request;
  const hits = data?.hits.filter(h => documents.some(d => d.id === h.documentId && d.revision === h.revision));
  return <div className="kb-search">
    <h3>检索测试</h3><p>{mode === 'hybrid' ? '综合原文匹配、分词和字符片段相似度，使用 RRF 合并排名。' :
      '按原文和关键词查找，使用 BM25 排序。'}</p>
    <form className="kb-controls" onSubmit={e => {
      e.preventDefault();
      if (!query.trim() || pending) return;
      void request.submit(basePath(base.id) + '/search', {query:query.trim(),mode,limit}, 'search');
    }}>
      <Input aria-label="检索词" placeholder="输入问题、关键词或编号" value={query} maxLength={500}
        onChange={e => {setQuery(e.target.value);request.reset();}} disabled={pending}/>
      <Select aria-label="检索方式" disabled={pending} value={mode} onValueChange={v => {setMode(v);request.reset();}}>
        <option value="text">全文检索</option>
        <option value="hybrid">混合检索</option>
      </Select>
      <Select aria-label="返回条数" disabled={pending} value={String(limit)} onValueChange={v => {setLimit(Number(v));request.reset();}}>
        {[3,5,10,20].map(n => <option key={n} value={n}>前 {n} 条</option>)}
      </Select>
      <Button type="submit" variant="default" disabled={!query.trim() || pending} loading={pending} loadingLabel="检索中…"><Search/>检索</Button>
    </form>
    {error && <p role="alert">{error}</p>}
    {data && hits && <>
      <p role="status">{hits.length ? '找到 ' + hits.length + ' 个相关片段' : '没有找到可查看的相关片段'} · {data.tookMs} ms</p>
      {hits.map((h,i) => <button className="kb-hit" key={h.documentId + ':' + h.chunk.index} onClick={() =>
        read({baseId:base.id, documentId:h.documentId, revision:h.revision, name:h.name, index:h.chunk.index})}>
        <strong>{i + 1}. {h.name} <ChevronRight/></strong>
        <small>{locationLabel(h.chunk)}{h.chunk.heading && ' · ' + h.chunk.heading}</small>
        <span>{h.chunk.text}</span>
        <small>{h.exact && '原文匹配 · '}{h.lexicalRank > 0 && 'BM25 第 ' + h.lexicalRank + ' 名 · '}
          {h.characterRank > 0 && '字符相似度第 ' + h.characterRank + ' 名 · '}
          {data.mode === 'hybrid' ? 'RRF ' : '得分 '}{h.score.toFixed(4)}</small>
      </button>)}
    </>}
  </div>;
}
