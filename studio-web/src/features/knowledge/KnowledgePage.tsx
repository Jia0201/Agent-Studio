import { useEffect, useRef, useState, type ReactNode } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { ArrowLeft, Grid2X2, List, Plus, Search, SlidersHorizontal, Upload } from 'lucide-react';
import { Button, Input, Select, StudioQueryError, Tooltip } from '@/shared/ui';
import { DirectoryPagination } from '@/shared/ui/DirectoryPagination';
import { HomeLinkArt } from '@/features/studio/HomeLinkArt';
import { BookIcon, KnowledgeItems, type BaseAction } from './KnowledgeItems';
import { useResourceLocation } from '@/features/resources/lib/useResourceLocation';
import { message, useCatalog, useDetail, useScopeKey, type Detail, type Doc } from './api';
import { ReindexDialog } from './Processing';
import { Identifier } from './Identifier';
import { RetrievalPage } from './SearchTab';
import { QueryPage } from './QueryPage';
import { Documents } from './Documents';
import { OriginalPreview, type OriginalTarget } from './OriginalPreview';
import { accept, BaseDialog, DeleteDialog, UploadPage, mergeFiles } from './Manage';
import './knowledge.css';

export default function KnowledgePage({testing=false}:{testing?:boolean}) {
  const route = useResourceLocation();
  const catalog = useCatalog(true);
  const scope = useScopeKey();
  const client = useQueryClient();
  const [create, creating] = useState(false);
  const [manage, setManage] = useState<BaseAction>();
  const [view, setView] = useState<'cards'|'list'>('cards');
  const [search, setSearch] = useState('');
  const [access, setAccess] = useState('all');
  const refresh = () => client.invalidateQueries({queryKey:scope});
  const scopeKey = JSON.stringify(scope);
  const picker = useRef<HTMLInputElement>(null);
  const destination = useRef<string | null>(null);
  const [batch, setBatch] = useState<{scope:string;id:string;files:File[]}>();
  const importing = route.query.get('tab') === 'import';
  const selectedFiles = importing && batch?.scope === scopeKey && batch.id === route.id ? batch.files : undefined;
  useEffect(() => {
    if (batch && !selectedFiles) setBatch(undefined);
  },[batch,selectedFiles]);

  function startImport(id:string, selection:FileList | null) {
    if (!selection?.length) return;
    setBatch({scope:scopeKey,id,files:mergeFiles([],selection)});
    route.change({resource:id,tab:'import',fromList:route.id ? null : '1'},importing);
  }
  function pickFiles(id:string) {
    destination.current = id;
    // Keep the native picker inside the initiating user gesture. Cancel does not navigate.
    picker.current?.click();
  }
  const fileInput = <input type="file" ref={picker} key={scopeKey} multiple hidden accept={accept}
    aria-label="导入文档文件" onChange={e => {
      const id = destination.current;
      destination.current = null;
      if (id) startImport(id,e.currentTarget.files);
      e.currentTarget.value = '';
    }}/>;
  if (testing || (route.id && route.query.get('tab') === 'retrieval')) return <RetrievalPage
    key={[...scope,route.id].join(':')} baseId={route.id} catalog={catalog.isSuccess ? catalog.data : undefined}
    catalogError={catalog.isError ? message(catalog.error) : undefined}
    back={testing ? undefined : () => route.change({resource:route.id,tab:null},true)} refresh={refresh}/>;
  if (route.id) return <Workspace key={[...scope, route.id].join(':')} id={route.id}
    queryPage={route.query.get('tab') === 'query'} openQuery={() => route.change({resource:route.id,tab:'query'})}
    closeQuery={() => route.change({resource:route.id,tab:null},true)}
    selectedFiles={selectedFiles} fileInput={fileInput}
    openUpload={() => pickFiles(route.id)} dropFiles={files => startImport(route.id,files)}
    closeUpload={completed => route.change({resource:!completed && route.query.has('fromList') ? null : route.id,tab:null,fromList:null},true)}
    openTest={() => route.change({resource:route.id,tab:'retrieval'})}
    back={() => route.change({resource:null,tab:null})} refresh={refresh}/>;

  const keyword = search.trim().toLowerCase();
  const items = (catalog.data?.items ?? []).filter(item =>
    (access === 'all' || item.canManage === (access === 'manage')) &&
    (item.name + ' ' + (item.knowledgeId || item.id) + ' ' + item.description).toLowerCase().includes(keyword));
  const size = route.pageSize;
  const page = Math.min(route.page, Math.max(1, Math.ceil(items.length / size)));
  const resetPage = () => {
    if (route.page > 1) route.change({page:null}, true);
  };
  const filtered = !!keyword || access !== 'all';
  const selected = manage && catalog.data?.items.find(item => item.id === manage.id && item.canManage);
  const close = () => setManage(undefined);
  const saved = () => {close(); refresh();};

  return <section className="studio-directory kb-directory" aria-label="知识库管理" aria-busy={catalog.isPending}>
    {catalog.data?.items.some(item => item.canManage) && fileInput}
    <div className="studio-content-toolbar">
      <label className="studio-search-field">
        <Search/>
        <Input type="search" aria-label="搜索知识库" placeholder="搜索名称、ID 或描述…"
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
          onOpen={id => route.change({resource:id})} onManage={item => item.action === 'upload'
            ? pickFiles(item.id) : setManage(item)}/>
      ) : filtered ? (
        <div className="studio-empty-inline">
          <Search/><h2>没有匹配的知识库</h2>
          <Button onClick={() => {setSearch(''); setAccess('all'); resetPage();}}>清除筛选</Button>
        </div>
      ) : (
        <div className="studio-empty-inline kb-empty">
          <HomeLinkArt art="cards"/>
          <h2>暂无知识库</h2>
          <p>新建知识库并导入资料，在可见范围内供多个 Agent 检索。</p>
        </div>
      )}
    </div>
    {catalog.isSuccess && <DirectoryPagination label="知识库" total={items.length} page={page} pageSize={size}
      onPage={n => route.change({page:String(n)})}
      onPageSize={n => route.change({pageSize:String(n),page:null})}/>}
    {create && catalog.data && <BaseDialog onClose={() => creating(false)} onSuccess={b => {
      creating(false); refresh(); route.change({resource:b.id}, true);
    }}/>}
    {selected && manage?.action === 'edit' && <BaseDialog base={selected} onClose={close} onSuccess={saved}/>}
    {selected && manage?.action === 'delete' && <DeleteDialog base={selected} onClose={close} onSuccess={saved}/>}
  </section>;
}

function Workspace({id,back,refresh,openTest,selectedFiles,fileInput,openUpload,dropFiles,closeUpload,queryPage,openQuery,closeQuery}: {
  queryPage:boolean; openQuery:()=>void; closeQuery:()=>void;
  selectedFiles?:File[]; fileInput:ReactNode; dropFiles:(files:FileList)=>void; openUpload:()=>void; closeUpload:(completed:boolean)=>void; id:string; openTest:()=>void; back:()=>void; refresh:()=>void}) {
  const detail = useDetail(id);
  const client = useQueryClient();
  const scope = useScopeKey();
  const [documentId, selectDocument] = useState<string | undefined>(() =>
    new URLSearchParams(window.location.search).get('document') || undefined);
  const [listVersion, resetList] = useState(0);
  const [target, setTarget] = useState<OriginalTarget>();
  const [remove, setRemove] = useState<Doc>();
  const [reindex, setReindex] = useState<Doc[]>();
  const goBack = <Button variant="ghost" onClick={back}><ArrowLeft/>知识库</Button>;
  if (detail.isPending) return <div className="kb-state" role="status">正在读取文档…{goBack}</div>;
  if (detail.isError) return <StudioQueryError error={message(detail.error)} label="重新读取"
    retry={refresh} busy={detail.isFetching}>{goBack}</StudioQueryError>;
  const {base, documents, processing} = detail.data;
  const processingFiles = documents.some(d => d.indexStatus === 'pending' || d.indexStatus === 'processing');
  const canRebuild = !!processing && base.canManage;
  function edited(doc:Doc) {
    client.setQueryData<Detail>([...scope,'base', id], current => current && ({
      ...current, documents:current.documents.map(item => item.id === doc.id ? doc : item),
    }));
    if (target?.documentId === doc.id) setTarget({...target,revision:doc.revision});
    refresh();
  }
  const active = target && documents.find(d => d.id === target.documentId && d.revision === target.revision);
  if (queryPage) return processing
    ? <QueryPage base={base} processing={processing} processingFiles={processingFiles} onClose={closeQuery} refresh={refresh}/>
    : <div className="kb-state" role="alert">仅创建者或管理员可配置查询策略。{goBack}</div>;
  if (selectedFiles) return base.canManage ? <UploadPage base={base} detail={detail.data} initialFiles={selectedFiles}
    initialFolder={documents.find(d => d.id === documentId)?.folder ?? ''} onClose={closeUpload}
    onSuccess={(_,doc) => {selectDocument(doc.id); resetList(n => n+1); refresh();}}/>
    : <div className="kb-state" role="alert">仅创建者或管理员可导入文档。{goBack}</div>;
  return <section className="kb-space">
    <header className="kb-top">
      <Tooltip content="返回知识库"><Button size="icon" variant="ghost" aria-label="返回知识库" onClick={back}><ArrowLeft/></Button></Tooltip>
      <BookIcon id={base.id}/>
      <div className="kb-title">
        <h2 title={base.name}>{base.name}</h2>
        <Identifier id={base.knowledgeId || base.id} key={base.knowledgeId || base.id}/>
      </div>
      <div className="kb-controls">
        {processing && <Button onClick={openQuery} aria-label="查询策略"><SlidersHorizontal/>查询策略</Button>}
        <Button aria-label="检索测试" onClick={openTest}><Search/>检索测试</Button>
        {base.canManage && <>{fileInput}<Button variant="default" onClick={openUpload}><Upload/>导入文档</Button></>}
      </div>
    </header>
    <Documents key={listVersion} detail={detail.data} selectedId={documentId} selectDocument={selectDocument}
      read={setTarget} edited={edited} rebuild={setReindex} remove={setRemove}
      upload={openUpload} dropFiles={dropFiles}/>
    {reindex && canRebuild && processing && <ReindexDialog base={base} selected={reindex} processing={processing}
      documents={documents} onClose={() => setReindex(undefined)} refresh={refresh}/>}
    {remove && base.canManage && <DeleteDialog base={base} doc={remove} onClose={() => setRemove(undefined)}
      onSuccess={() => {setRemove(undefined); refresh();}}/>}
    {target && active && <OriginalPreview target={target} key={target.documentId + target.revision}
      onClose={() => setTarget(undefined)}/>}
    {target && !active && <p role="alert">文档已不可用。<Button onClick={() => setTarget(undefined)}>关闭</Button></p>}
  </section>;
}
