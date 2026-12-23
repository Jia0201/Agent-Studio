import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { ArrowLeft, ChevronRight, Files, Folder, FolderOpen, Grid2X2, List, Plus, Search, Trash2, Upload } from 'lucide-react';
import { api } from '@/shared/api/client';
import { Button, Input, RefreshButton, Select, StudioQueryError, Tooltip } from '@/shared/ui';
import { DirectoryPagination } from '@/shared/ui/DirectoryPagination';
import { HomeLinkArt } from '@/features/studio/HomeLinkArt';
import { BookIcon, DocumentIcon, KnowledgeItems, Permission, time } from './KnowledgeItems';
import { useResourceLocation } from '@/features/resources/lib/useResourceLocation';
import { basePath, locationLabel, message, useCatalog, useRequest, useScopeKey, type Base, type Catalog, type Detail, type Doc, type Result } from './api';
import { Reader, type Target } from './Reader';
import { CreateDialog, DeleteDialog, prettySize, UploadDialog } from './Manage';
import './knowledge.css';

export default function KnowledgePage() {
  const route = useResourceLocation();
  const catalog = useCatalog(true);
  const scope = useScopeKey();
  const client = useQueryClient();
  const [create, creating] = useState(false);
  const [view, setView] = useState<'cards'|'list'>('cards');
  const [search, setSearch] = useState('');
  const [access, setAccess] = useState('all');
  const refresh = () => client.invalidateQueries({queryKey:scope});
  if (route.id) return <Workspace key={route.id} id={route.id} catalog={catalog.isSuccess ? catalog.data : undefined}
    back={() => route.change({resource:null})} refresh={refresh}/>;

  const keyword = search.trim().toLowerCase();
  const items = (catalog.data?.items ?? []).filter(item =>
    (access === 'all' || item.canManage === (access === 'manage')) &&
    (item.name + ' ' + item.description).toLowerCase().includes(keyword));
  const size = route.pageSize;
  const page = Math.min(route.page, Math.max(1, Math.ceil(items.length / size)));
  const resetPage = () => {
    if (route.page > 1) route.change({page:null}, true);
  };
  const filtered = !!keyword || access !== 'all';

  return <section className="studio-directory kb-directory" aria-label="知识库管理" aria-busy={catalog.isPending}>
    <div className="studio-content-toolbar">
      <label className="studio-search-field">
        <Search/>
        <Input type="search" aria-label="搜索知识库" placeholder="搜索知识库名称或描述…"
          value={search} onChange={e => {setSearch(e.target.value); resetPage();}}/>
      </label>
      <Select aria-label="知识库权限" value={access} onValueChange={value => {setAccess(value); resetPage();}}>
        <option value="all">全部权限</option>
        <option value="manage">可管理</option>
        <option value="read">只读</option>
      </Select>
      <div className="kb-directory-actions">
        <div className="segment" role="group" aria-label="显示方式">
          {(['cards', 'list'] as const).map(mode => {
            const label = mode === 'cards' ? '卡片' : '列表';
            return <Tooltip content={label} key={mode}>
              <Button size="icon" variant="ghost" aria-label={'知识库' + label + '视图'} aria-pressed={view === mode}
                className={view === mode ? 'active' : ''} onClick={() => setView(mode)}>
                {mode === 'cards' ? <Grid2X2/> : <List/>}
              </Button>
            </Tooltip>;
          })}
        </div>
        <RefreshButton iconOnly aria-label="刷新知识库" busy={catalog.isFetching} onRefresh={refresh} />
        <Button variant="default" disabled={!catalog.isSuccess} onClick={() => creating(true)}><Plus/>新建知识库</Button>
      </div>
    </div>
    <div className="studio-directory-scroll" key={[page, size, view, access, keyword].join('-')}>
      {catalog.isPending ? (
        <div className="studio-skeleton-grid studio-app-grid" role="status" aria-label="正在读取知识库">
          {[0,1,2,3].map(n => <div key={n}/>)}
        </div>
      ) : catalog.isError ? (
        <StudioQueryError error={message(catalog.error)} busy={catalog.isFetching} retry={refresh}/>
      ) : items.length ? (
        <KnowledgeItems items={items.slice((page - 1) * size, page * size)} view={view}
          onOpen={id => route.change({resource:id})}/>
      ) : filtered ? (
        <div className="studio-empty-inline">
          <Search/><h2>没有匹配的知识库</h2>
          <Button onClick={() => {setSearch(''); setAccess('all'); resetPage();}}>清除筛选</Button>
        </div>
      ) : (
        <div className="studio-empty-inline kb-empty">
          <HomeLinkArt art="cards"/>
          <h2>暂无知识库</h2>
          <p>新建知识库并导入文档，同一租户下的多个 Agent 都可以使用这些资料。</p>
        </div>
      )}
    </div>
    {catalog.isSuccess && <DirectoryPagination label="知识库" total={items.length} page={page} pageSize={size}
      onPage={n => route.change({page:String(n)})}
      onPageSize={n => route.change({pageSize:String(n),page:null})}/>}
    {create && catalog.data && <CreateDialog onClose={() => creating(false)} onSuccess={b => {
      creating(false); refresh(); route.change({resource:b.id}, true);
    }}/>}
  </section>;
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
  if (detail.isPending) return <div className="kb-state" role="status">正在读取文档…{goBack}</div>;
  if (detail.isError) return <StudioQueryError error={message(detail.error)} label="重新读取"
    retry={refresh} busy={detail.isFetching}>{goBack}</StudioQueryError>;
  const {base, documents} = detail.data;
  const counts = new Map<string, number>();
  for (const d of documents) counts.set(d.folder, (counts.get(d.folder) ?? 0) + 1);
  const folders = [...counts.keys()].sort((a,b) => a.localeCompare(b,'zh-CN'));
  const current = folder !== undefined && counts.has(folder) ? folder : undefined;
  const shown = documents.filter(d => (current === undefined || d.folder === current) &&
    (d.name + ' ' + d.folder).toLowerCase().includes(filter.trim().toLowerCase()));
  const active = target && documents.some(d => d.id === target.documentId && d.revision === target.revision);
  return <section className="kb-space">
    <header className="kb-top">
      <Tooltip content="返回知识库"><Button size="icon" variant="ghost" aria-label="返回知识库" onClick={back}><ArrowLeft/></Button></Tooltip>
      <BookIcon id={base.id}/>
      <div className="kb-title">
        <h2 title={base.name}>{base.name}</h2>
        <div className="studio-card-sub"><Permission base={base}/>全租户可读 · 混合检索</div>
      </div>
      <div className="kb-controls">
        <RefreshButton iconOnly aria-label="刷新文档" busy={detail.isFetching} onRefresh={refresh} />
        {base.canManage && <>
          <Tooltip content="删除知识库"><Button size="icon" className="kb-danger" aria-label="删除知识库" onClick={() => setRemove('base')}><Trash2/></Button></Tooltip>
          <Button variant="default" onClick={() => importing(true)}><Upload/>导入文档</Button>
        </>}
      </div>
    </header>
    <nav className="tabs kb-tabs" aria-label="知识库功能">
      <button aria-pressed={tab === 'documents'} onClick={() => setTab('documents')}><Files/>文档 <small>{documents.length}</small></button>
      <button aria-pressed={tab === 'search'} onClick={() => setTab('search')}><Search/>检索测试</button>
      <span className="kb-grow"/>
      <small>自动刷新<span> · {time(detail.dataUpdatedAt)}</span></small>
    </nav>
    {tab === 'documents' ? <div className="kb-documents">
      <aside aria-label="文档目录">
        <h3>目录</h3>
        <button aria-pressed={current == null} onClick={() => selectFolder(undefined)}><FolderOpen/>全部文档<span>{documents.length}</span></button>
        {folders.map(f => <button title={f || '根目录'} key={f} aria-pressed={current === f} onClick={() => selectFolder(f)}>
          {current === f ? <FolderOpen/> : <Folder/>}<strong>{f || '根目录'}</strong><span>{counts.get(f)}</span></button>)}
      </aside>
      <div className="kb-main">
        {base.description && <p className="kb-description">{base.description}</p>}
        <div className="kb-controls">
          <label className="studio-search-field"><Search/><Input type="search" placeholder="搜索文件名或目录" aria-label="搜索文件名或目录"
            value={filter} onChange={e => setFilter(e.target.value)}/></label>
          <span className="kb-grow"/><small>{shown.length} 份文档 · {shown.reduce((n,d) => n + d.chunkCount,0)} 个片段</small>
        </div>
        {!shown.length ? <div className="studio-empty-inline kb-empty">
          {documents.length ? <Search/> : <HomeLinkArt art="cards"/>}
          <h3>{documents.length ? '没有匹配的文档' : '还没有文档'}</h3>
          {documents.length ? <Button onClick={() => {setFilter('');selectFolder(undefined);}}>清除筛选</Button> :
            base.canManage && <p>导入 TXT、Markdown、CSV、文字型 PDF 或 DOCX 后，即可查看内容和测试检索。</p>}
        </div> :
          <div className="kb-rows" data-manage={base.canManage}>
            <div className="kb-row kb-heading"><span>文档</span><span>片段数</span><span>大小</span><span>更新时间</span><span/></div>
            {shown.map(d => <div className="kb-row" key={d.id}>
              <button className="kb-file" onClick={() => setTarget({baseId:id, documentId:d.id, name:d.name, revision:d.revision})}>
                <DocumentIcon name={d.name}/><span><strong>{d.name}</strong><small>{d.folder || '根目录'} · v{d.revision}</small></span>
              </button>
              <span>{d.chunkCount}</span><span>{prettySize(d.size)}</span><span>{time(d.updatedAt)}</span>
              {base.canManage && <Button className="kb-danger" variant="ghost" size="icon" aria-label={'删除 ' + d.name} onClick={() => setRemove(d)}><Trash2/></Button>}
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
    <form className="kb-controls" onSubmit={e => {
      e.preventDefault();
      if (!query.trim() || pending) return;
      void request.submit(basePath(base.id) + '/search', {query:query.trim(),mode,limit}, 'search');
    }}>
      <label className="studio-search-field"><Search/>
        <Input aria-label="检索词" placeholder="输入问题、关键词或编号" value={query} maxLength={500}
          onChange={e => {setQuery(e.target.value);request.reset();}} disabled={pending}/>
      </label>
      <Select aria-label="检索方式" disabled={pending} value={mode} onValueChange={v => {setMode(v);request.reset();}}>
        <option value="text">全文检索</option>
        <option value="hybrid">混合检索</option>
      </Select>
      <Select aria-label="返回条数" disabled={pending} value={String(limit)} onValueChange={v => {setLimit(Number(v));request.reset();}}>
        {[3,5,10,20].map(n => <option key={n} value={n}>前 {n} 条</option>)}
      </Select>
      <Button type="submit" variant="default" disabled={!query.trim() || pending} loading={pending} loadingLabel="检索中…">检索</Button>
    </form>
    <p>{mode === 'hybrid' ? '综合原文匹配、分词和字符片段相似度，使用 RRF 合并排名。' :
      '按原文和关键词查找，使用 BM25 排序。'}</p>
    {!data && !pending && !error && <div className="studio-empty-inline kb-empty">
      <Search/><h3>{documents.length ? '输入检索词，查看命中片段' : '导入文档后即可测试检索'}</h3>
      {!!documents.length && <p>在 {documents.length} 份文档中查找，点击结果可定位到原文。</p>}
    </div>}
    {error && <p role="alert">{error}</p>}
    {data && hits && <>
      <p role="status">{hits.length ? '找到 ' + hits.length + ' 个相关片段' : '没有找到可查看的相关片段'} · {data.tookMs} ms</p>
      {hits.map((h,i) => <button className="kb-hit" key={h.documentId + ':' + h.chunk.index} onClick={() =>
        read({baseId:base.id, documentId:h.documentId, revision:h.revision, name:h.name, index:h.chunk.index})}>
        <strong><DocumentIcon name={h.name}/>{i + 1}. {h.name}<ChevronRight/></strong>
        <small>{locationLabel(h.chunk)}{h.chunk.heading && ' · ' + h.chunk.heading}</small>
        <span>{h.chunk.text}</span>
        <small>{h.exact && <span className="studio-status studio-status--succeeded">原文匹配</span>}{h.lexicalRank > 0 && 'BM25 第 ' + h.lexicalRank + ' 名 · '}
          {h.characterRank > 0 && '字符相似度第 ' + h.characterRank + ' 名 · '}
          {data.mode === 'hybrid' ? 'RRF ' : '得分 '}{h.score.toFixed(4)}</small>
      </button>)}
    </>}
  </div>;
}
