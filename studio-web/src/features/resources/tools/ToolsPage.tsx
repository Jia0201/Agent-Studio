import {useEffect, useRef, useState} from 'react';
import {useQuery, useQueryClient} from '@tanstack/react-query';
import {ArrowRight, Grid2X2, List, Plus, Search, Trash2, Upload, X} from 'lucide-react';
import {ApiError, formatDate, type Actor} from '@/shared/api/client';
import {clientUuid} from '@/shared/lib/uuid';
import {ActionStatus, Button, Dialog, DialogContent, DialogDescription, DialogTitle, Input, Select, StudioQueryError, Tooltip} from '@/shared/ui';
import {BatchTransfer} from '@/shared/ui/BatchTransfer';
import {DirectoryPagination} from '@/shared/ui/DirectoryPagination';
import {CardCreatedTime} from '@/shared/ui/CardCreatedTime';
import {useResourceLocation} from '../lib/useResourceLocation';
import {deleteTool, failure, get, initial, kindKeys, kinds, list, readFile, save, statuses, type Config, type Summary} from './toolsApi';
import {portableTool} from './toolConfiguration';
import {ToolIcon} from './ToolIcon';
import {ToolEditor} from './ToolEditor';
import '../styles/resources.css';
import './tools.css';

type PageProps = {actor:Actor;onHref:(href:string)=>void};
function Status({item}:{item:Summary}) {
  const tone = {published:'succeeded',modified:'unknown',draft:'default'}[item.status];
  return <span className={'studio-status studio-status--'+tone}>{statuses[item.status]}</span>;
}
function Start({choose}:{choose:(config:Config)=>void}) {
  const input = useRef<HTMLInputElement>(null);
  const [error,setError]=useState('');
  const [reading,setReading]=useState(false);
  async function upload(files:FileList|null) {
    if (!files?.length || reading) return;
    if (files.length !== 1) return setError('一次只能上传一个源文件。');
    setReading(true);
    try { choose(await readFile(files[0])); }
    catch (cause) { setError((cause as Error).message); }
    finally { setReading(false); if(input.current) input.current.value=''; }
  }
  return <div className="tt-start">
    <div className="tt-kinds">{kindKeys.map(kind=><button type="button" key={kind} disabled={reading} onClick={()=>choose(initial(kind))}>
      <ToolIcon kind={kind}/><span><strong>{kinds[kind].label}</strong><small>{kinds[kind].hint}</small></span><ArrowRight/>
    </button>)}</div>
    <input hidden ref={input} aria-label="上传工具文件" type="file" accept=".py,.java,.js,.cjs" onChange={e=>void upload(e.target.files)}/>
    <button type="button" className="tt-drop" disabled={reading} onClick={()=>input.current?.click()}
      onDragOver={e=>e.preventDefault()} onDrop={e=>{e.preventDefault();void upload(e.dataTransfer.files);}}>
      <Upload/><span><strong>{reading?'正在读取…':'上传本地文件'}</strong><small>拖入 .java、.py、.js 或 .cjs 文件，最大 16 KiB</small></span>
    </button>
    {error && <p role="alert" className="tt-error">{error}</p>}
  </div>;
}

function DeleteToolDialog({item,close,deleted}:{item:Summary;close:()=>void;deleted:()=>void}) {
  const [key]=useState(clientUuid);
  const [busy,setBusy]=useState(false);
  const [error,setError]=useState('');
  const pending=useRef(false);
  const active=useRef(true);
  useEffect(()=>{active.current=true;return ()=>{active.current=false;};},[]);
  async function confirm() {
    if (pending.current) return;
    pending.current=true;
    setBusy(true);
    setError('');
    try {
      await deleteTool(item,key);
      if (active.current) deleted();
    } catch(cause) {
      if (active.current) setError(cause instanceof ApiError && cause.code==='RESOURCE_VERSION_CONFLICT'
        ? '工具已更新，请刷新列表后再删除。' : failure(cause));
    } finally {
      pending.current=false;
      if(active.current) setBusy(false);
    }
  }
  return <Dialog open onOpenChange={open=>{if(!open && !pending.current)close();}}>
    <DialogContent className="tt-modal tt-confirm">
      <DialogTitle>删除工具「{item.name}」？</DialogTitle>
      <DialogDescription>{item.publishedVersionId?'删除后将无法再为智能体绑定该工具。':'删除后将无法恢复此草稿。'}</DialogDescription>
      {error && <p role="alert" className="tt-error">{error}</p>}
      <div className="dialog-actions"><Button disabled={busy} onClick={close}>取消</Button>
        <Button className="studio-btn-danger" loading={busy} loadingLabel="删除中…" onClick={()=>void confirm()}>确认删除</Button></div>
    </DialogContent>
  </Dialog>;
}

export default function ToolsPage(props:PageProps) {
  return <ToolDirectory key={JSON.stringify([props.actor.workspaceId,props.actor.userId])} {...props}/>;
}

function ToolDirectory({actor,onHref}:PageProps) {
  const route=useResourceLocation();
  const client=useQueryClient();
  const {page,pageSize,change,id,query}=route;
  const scope=[actor.workspaceId,actor.userId];
  const created=useRef('');
  const [chooser,setChooser]=useState(false);
  const [deleting,setDeleting]=useState<Summary>();
  const [seed,setSeed]=useState<Config>();
  const [search,setSearch]=useState(route.search);
  const [cards,setCards]=useState(true);
  const kind=query.get('kind') ?? '', status=query.get('status') ?? '';
  const isNew=id==='new';
  const draftKind=kindKeys.find(k=>k===query.get('create')) ?? 'http';
  const filtered=!!(route.search || kind || status);
  useEffect(()=>setSearch(route.search),[route.search]);
  useEffect(()=>{
    if (id || search===route.search) return;
    const timer=setTimeout(()=>change({search,page:null},true),300);
    return ()=>clearTimeout(timer);
  },[id,search,route.search]);
  const directory=useQuery({
    queryKey:['custom-tools',...scope,route.search,kind,status,page,pageSize],
    queryFn:({signal})=>list(route.search,kind,status,page,pageSize,signal),enabled:!id,retry:false,
  });
  const detail=useQuery({
    queryKey:['custom-tool',...scope,id], queryFn:({signal})=>get(id,signal),
    enabled:!!id && !isNew,retry:false,staleTime:0,refetchOnWindowFocus:false,
  });
  function start(config:Config) {
    created.current='';
    setChooser(false);
    setSeed(config);
    change({resource:'new',create:config.kind});
  }
  function close() {change({resource:null,create:null});}
  function open(resource:string) {change({resource});}
  const items=directory.data?.items ?? [];
  const refresh=()=>client.invalidateQueries({queryKey:['custom-tools',...scope]});
  function removed(item:Summary) {
    setDeleting(undefined);
    client.removeQueries({queryKey:['custom-tool',...scope,item.id]});
    if(item.publishedVersionId) void client.invalidateQueries({queryKey:['agent-resources']});
    if(page>1 && items.length===1) {
      void client.invalidateQueries({queryKey:['custom-tools',...scope],refetchType:'none'});
      change({page:String(page-1)},true);
    } else void refresh();
  }
  function deleteButton(item:Summary) {
    return <Tooltip content="删除工具"><button type="button" aria-label={'删除工具 '+item.name}
      className="studio-card-icon-btn studio-card-icon-btn--danger"
      onClick={()=>setDeleting(item)}><Trash2/></button></Tooltip>;
  }
  const noAccess=directory.error instanceof ApiError && directory.error.status===403;
  if(id) return <div className="tt-page">
    {isNew || detail.data ? <ToolEditor key={isNew || created.current===id ? 'new' : id}
      seed={isNew ? seed ?? initial(draftKind) : detail.data!.configuration} existing={isNew ? undefined:detail.data}
      scope={scope} onClose={close} onHref={onHref} onCreated={resource=>{created.current=resource;change({resource,create:null},true);}}/>
      : <div className="studio-empty-inline"><Button onClick={close}>返回工具</Button>
        {detail.isError?<StudioQueryError error={detail.error} retry={()=>detail.refetch()}/> : <span role="status">正在读取工具…</span>}</div>}
  </div>;
  const showStarter=directory.isSuccess && !filtered && page===1 && !items.length;
  return <section className="tt-page studio-directory" aria-label="工具目录">
    <div className="studio-content-toolbar">
      <label className="studio-search-field"><Search/><Input type="search" aria-label="搜索工具"
        placeholder="搜索工具名称或函数名" value={search} onChange={e=>setSearch(e.target.value)}/></label>
      <Select aria-label="工具状态" value={status || 'all'} onValueChange={v=>change({status:v==='all'?null:v,search,page:null})}>
        <option value="all">全部状态</option>{Object.entries(statuses).map(([v,label])=><option key={v} value={v}>{label}</option>)}
      </Select>
      <div className="segment tt-filter" role="group" aria-label="工具类型">
        {(['',...kindKeys] as const).map(k=><button type="button" key={k} aria-pressed={kind===k} className={kind===k?'active':''}
          onClick={()=>change({kind:k,search,page:null})}>{k?kinds[k].label:'全部'}</button>)}
      </div>
      <ActionStatus active={directory.isFetching&&!directory.isPending} label="正在更新…"/>
      <div className="tt-actions">
        <div className="segment tt-view">{[Grid2X2,List].map((Icon,i)=><Tooltip key={i} content={i?'列表':'卡片'}>
          <button type="button" aria-label={i?'列表视图':'卡片视图'} aria-pressed={cards===(i===0)} className={cards===(i===0)?'active':''}
            onClick={()=>setCards(i===0)}><Icon/></button></Tooltip>)}</div>
        <BatchTransfer kind="tool" label="工具" items={items} total={directory.data?.total} disabled={noAccess}
          page={page} pageSize={pageSize}
          loadPage={async(n,size,signal)=>(await list(route.search,kind,status,n,size,signal)).items}
          exportItem={async(item,signal)=>portableTool((await get(item.id,signal)).configuration)}
          parseItem={portableTool} importItem={config=>save(config)} onImported={refresh}
          importHint="不会自动运行或发布。请先检查源码和目标空间的连接授权。"/>
        <Button variant="default" disabled={noAccess} onClick={()=>setChooser(true)}><Plus/>新建工具</Button>
      </div>
    </div>
    <div className="studio-directory-scroll" key={JSON.stringify([page,pageSize,route.search,kind,status,cards])}>
      {directory.isPending ? <div role="status" className="studio-skeleton-grid" aria-label="正在读取工具">{[1,2,3,4].map(i=><div key={i}/>)}</div>
        : noAccess ? <div className="studio-empty-inline" role="alert">没有当前空间的工具访问权限</div>
        : directory.isError ? <StudioQueryError error={directory.error} retry={()=>directory.refetch()} busy={directory.isFetching}/>
        : !items.length && !showStarter ? <div className="studio-empty-inline"><h2>没有符合条件的工具</h2>
          <Button onClick={()=>{setSearch('');change({kind:null,status:null,search:null,page:null});}}>清除筛选</Button></div>
        : cards ? <div className="studio-app-grid tt-grid">{items.map(item=><article key={item.id} className="studio-app-card">
          <button className="tt-card" type="button" onClick={()=>open(item.id)} aria-label={item.name}>
            <ToolIcon kind={item.kind}/>
            <span>
              <strong title={item.name}>{item.name}</strong>
              <span className="tt-card-sub"><Status item={item}/>{kinds[item.kind].label}</span>
            </span>
            {item.publishedRevision && <span className="tt-card-version">v{item.publishedRevision}</span>}
          </button>
          <code className="tt-card-function" title={item.functionName}>{item.functionName}</code>
          <p>{item.description}</p>
          <footer className="directory-card-footer directory-card-footer--timed">
            <CardCreatedTime value={item.createdAt}/>
            <div className="studio-card-quick-actions">{deleteButton(item)}</div>
            <Button variant="ghost" className="studio-card-open-btn" onClick={()=>open(item.id)}>编辑与调试<ArrowRight/></Button>
          </footer>
        </article>)}</div> : <div className="studio-table-scroll"><table className="studio-table" aria-label="工具列表">
          <thead><tr>{['工具名称','函数名','类型','状态','更新时间','操作'].map(t=><th key={t}>{t}</th>)}</tr></thead>
          <tbody>{items.map(item=><tr key={item.id}><td><button className="tt-row" onClick={()=>open(item.id)}><ToolIcon kind={item.kind}/>{item.name}</button></td>
            <td><code>{item.functionName}</code></td><td>{kinds[item.kind].label}</td><td><Status item={item}/></td>
            <td>{formatDate(item.updatedAt)}</td><td><div className="tt-row-actions">{deleteButton(item)}
              <Button size="sm" variant="ghost" onClick={()=>open(item.id)}>编辑与调试<ArrowRight/></Button></div></td></tr>)}</tbody>
        </table></div>}
      {showStarter && <div className="tt-welcome"><h2>创建第一个工具</h2><p>接入已有接口，或上传代码供智能体调用。发布后可在成员配置中选择工具版本。</p><Start choose={start}/></div>}
    </div>
    {directory.isSuccess && <DirectoryPagination label="工具" total={directory.data.total} page={page} pageSize={pageSize}
      onPage={n=>change({page:String(n)})} onPageSize={n=>change({page:null,pageSize:String(n)})}/>}
    {deleting && <DeleteToolDialog item={deleting} close={()=>setDeleting(undefined)} deleted={()=>removed(deleting)}/>}
    <Dialog open={chooser} onOpenChange={setChooser}><DialogContent className="tt-modal"><div className="tt-heading">
      <DialogTitle>新建工具</DialogTitle><Button size="icon" aria-label="关闭" variant="ghost" onClick={()=>setChooser(false)}><X/></Button></div>
      <DialogDescription>选择接入方式，或直接导入写好的文件。</DialogDescription>
      <Start choose={start}/>
    </DialogContent></Dialog>
  </section>;
}
