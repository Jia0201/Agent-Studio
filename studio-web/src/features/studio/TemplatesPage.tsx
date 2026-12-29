import { useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { BookOpenText, Plus, Search } from 'lucide-react';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle, Input, Select } from '@/shared/ui';
import { applicationTemplateSchema, detachedTemplateDraft, type DesignDocument } from '@agent-studio/contracts/legacy/agent/design-documents';
import type { AgentApplicationDetail, AgentApplicationList } from '@agent-studio/contracts/legacy/agent/applications';
import { api, errorText } from '@/shared/api/client';
import { clientUuid } from '@/shared/lib/uuid';
import { StudioQueryError } from '@/shared/ui';
import { defaultPageSize, DirectoryPagination } from '@/shared/ui/DirectoryPagination';
import { TemplateUseDialog, type ApplicationTemplateRecord } from './TemplateUseDialog';

type Template = Extract<DesignDocument, {kind:'application_template'}>;
type Item = ApplicationTemplateRecord;
export function TemplatesPage({onHref}:{onHref:(href:string)=>void}) {
  const client=useQueryClient();
  const list=useQuery({queryKey:['studio-templates'],queryFn:()=>api<{items:Item[]}>('/studio/design-documents?kind=application_template')});
  const [search,setSearch]=useState(''),[category,setCategory]=useState('all'),[page,setPage]=useState(1),[preview,setPreview]=useState<Item>(),[use,setUse]=useState<Item>();
  const [pageSize, setPageSize] = useState<number>(defaultPageSize);
  const [creating,setCreating]=useState(false),[discard,setDiscard]=useState(false),[source,setSource]=useState(''),[name,setName]=useState(''),[description,setDescription]=useState(''),[kind,setKind]=useState<Template['category']>('general');
  const [busy,setBusy]=useState(false),[error,setError]=useState('');
  const pending=useRef<{body:string;key:string}|null>(null);
  const apps=useQuery({queryKey:['template-source-applications'],queryFn:()=>api<AgentApplicationList>('/agent-applications?limit=100'),enabled:creating});
  const items=(list.data?.items??[]).filter(item=>(category==='all'||item.document.category===category)&&`${item.document.name} ${item.document.description}`.toLowerCase().includes(search.toLowerCase()));
  const current = Math.min(page, Math.max(1, Math.ceil(items.length / pageSize)));
  const categories={general:'通用',customer_service:'客服',knowledge:'知识',business:'业务'};
  const create=async()=>{
    if(!source||busy)return;setBusy(true);setError('');
    try {
      const app=await api<AgentApplicationDetail>(`/agent-applications/${source}`);
      const document=applicationTemplateSchema.parse({kind:'application_template',name,description,goal:app.application.goal,category:kind,definition:app.draft.definition});
      document.definition=detachedTemplateDraft(document);
      const body=JSON.stringify(document);if(!pending.current||pending.current.body!==body)pending.current={body,key:clientUuid()};
      await api('/studio/design-documents',{method:'POST',headers:{'Idempotency-Key':pending.current.key},body});
      setCreating(false);pending.current=null;await client.invalidateQueries({queryKey:['studio-templates']});
    }catch(cause){setError(errorText(cause));}finally{setBusy(false);}
  };
  return <section className="studio-directory"><div className="studio-content-toolbar"><label className="studio-search-field"><Search/><Input aria-label="搜索应用模板" placeholder="搜索模板名称、用途…" value={search} onChange={event=>{setSearch(event.target.value);setPage(1);}}/></label><Select aria-label="模板分类" value={category} onValueChange={value=>{setCategory(value);setPage(1);}}><option value="all">全部分类</option>{Object.entries(categories).map(([key,label])=><option key={key} value={key}>{label}</option>)}</Select><span className="studio-toolbar-spacer"/><Button onClick={()=>{setCreating(true);setSource('');setName('');setDescription('');setError('');}}>从应用创建模板</Button><Button variant="default" onClick={()=>onHref('/agents/new')}><Plus/>从空白创建</Button></div>
    <div className="studio-directory-scroll" key={`${current}-${pageSize}-${category}-${search}`}>{list.isPending?<div className="studio-loading" role="status">正在读取模板…</div>:list.error?<StudioQueryError error={list.error} retry={()=>list.refetch()}/>:items.length?<div className="studio-app-grid">{items.slice((current-1)*pageSize,current*pageSize).map(item=><article className="studio-app-card" key={item.id}><div className="studio-card-heading"><span className="studio-application-icon"><BookOpenText/></span><span className="studio-status">{categories[item.document.category]}</span></div><h2>{item.document.name}</h2><p>{item.document.description}</p><div className="studio-card-meta">{item.document.definition.members.length} 个成员 · v{item.revision}</div><footer className="directory-card-footer"><Button variant="ghost" size="sm" onClick={()=>setPreview(item)}>预览</Button><Button variant="ghost" className="studio-card-open-btn" onClick={()=>{setUse(item);setName(item.document.name.slice(0,60));setError('');}}>使用模板</Button></footer></article>)}</div>:<div className="studio-empty-inline"><h2>{search||category!=='all'?'没有符合条件的模板':'还没有应用模板'}</h2><p>将已有应用结构另存为自己的模板，复制时重新授权模型和工具。</p>{search||category!=='all'?<Button onClick={()=>{setSearch('');setCategory('all');setPage(1);}}>清除筛选</Button>:null}</div>}</div>
    {list.isSuccess && (
      <DirectoryPagination
        label="应用模板"
        total={items.length}
        page={current}
        pageSize={pageSize}
        onPage={setPage}
        onPageSize={size => { setPageSize(size); setPage(1); }}
        loading={list.isFetching}
      />
    )}
    <Dialog open={!!preview} onOpenChange={open=>{if(!open)setPreview(undefined);}}><DialogContent className="as-test-editor"><DialogTitle>{preview?.document.name}</DialogTitle><DialogDescription>{preview?.document.description}</DialogDescription><div className="as-test-editor__scroll">{preview?.document.definition.members.map(member=><section key={member.key}><h3>{member.name} · {member.role}</h3><p style={{whiteSpace:'pre-wrap'}}>{member.systemPrompt}</p></section>)}</div><footer><Button onClick={()=>setPreview(undefined)}>关闭</Button></footer></DialogContent></Dialog>
    <Dialog open={creating} onOpenChange={open=>{if(!open&&!busy)setDiscard(true);}}><DialogContent className="as-test-editor"><DialogTitle>从应用创建模板</DialogTitle><DialogDescription>仅复制结构与指令，不包含私人模型、凭据、工具授权或记忆。源应用不变。</DialogDescription><div className="as-test-editor__scroll"><div className="field"><label>来源应用</label><Select aria-label="来源应用" value={source} onValueChange={setSource}><option value="">选择我的应用</option>{apps.data?.items.map(app=><option key={app.id} value={app.id}>{app.name}</option>)}</Select></div><div className="field"><label htmlFor="template-name">模板名称</label><Input id="template-name" maxLength={120} value={name} onChange={event=>setName(event.target.value)}/></div><div className="field"><label htmlFor="template-description">用途说明</label><textarea id="template-description" maxLength={500} value={description} onChange={event=>setDescription(event.target.value)}/></div><Select aria-label="新模板分类" value={kind} onValueChange={value=>setKind(value as Template['category'])}>{Object.entries(categories).map(([key,label])=><option key={key} value={key}>{label}</option>)}</Select>{(error||apps.error)&&<p role="alert">{error||errorText(apps.error)}</p>}</div><footer className="as-inline-actions"><Button disabled={busy} onClick={()=>setDiscard(true)}>取消</Button><Button variant="default" disabled={busy||!source||!name.trim()} onClick={()=>void create()}>{busy?'保存中…':'保存模板'}</Button></footer></DialogContent></Dialog>
    <Dialog open={discard} onOpenChange={setDiscard}><DialogContent><DialogTitle>放弃未保存的模板？</DialogTitle><DialogDescription>来源应用不会改变。</DialogDescription><div className="as-inline-actions"><Button onClick={()=>setDiscard(false)}>继续编辑</Button><Button onClick={()=>{setDiscard(false);setCreating(false);}}>放弃修改</Button></div></DialogContent></Dialog>
    {use&&<TemplateUseDialog key={`${use.id}:${use.versionId}`} template={use} onClose={()=>setUse(undefined)} onHref={onHref}/>}
  </section>;
}
