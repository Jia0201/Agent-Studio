import { useEffect, useMemo, useRef, useState } from 'react';
import { DirectoryPagination } from '@/shared/ui/DirectoryPagination';
import { usePromptDirectory } from './usePromptDirectory';
import { useQueryClient } from '@tanstack/react-query';
import * as HoverText from '@radix-ui/react-tooltip';
import {
  AudioLines, Bot, Braces, Clock3, Copy, FileText, Image, ImagePlus, MessageSquareText,
  MoreHorizontal, Pencil, Plus, ScanText, Search, Settings2, Sparkles, Trash2, Video,
} from 'lucide-react';
import { Button, Dialog, DialogContent, DialogTitle, DialogDescription, ErrorMessage, StudioQueryError, Input, Select, Popover, PopoverTrigger, PopoverContent, Tooltip, ActionStatus, RefreshButton } from '@/shared/ui';
import { api, errorText, formatDate, type Actor } from '@/shared/api/client';
import { PromptTemplateEditorDialog } from './PromptTemplateEditorDialog';
import { promptOperations, type PromptTemplate } from '@/shared/lib/promptTypes';
import '@/shared/styles/prompts.css';

export function PromptTemplates({actor}:{actor:Actor}) {
  const returnFocus=useRef<HTMLElement|null>(null),detailRequest=useRef(0);
  const [opening,setOpening]=useState<PromptTemplate|null>(null);
  useEffect(()=>()=>{detailRequest.current++;},[]);
  const cancelOpening=()=>{detailRequest.current++;setOpening(null);};
  const restoreFocus=()=>requestAnimationFrame(()=>(returnFocus.current?.isConnected?returnFocus.current:document.querySelector<HTMLElement>('[data-new-template]'))?.focus());
  const client=useQueryClient();const [search,setSearch]=useState(''),[category,setCategory]=useState(''),[operation,setOperation]=useState(''),[sort,setSort]=useState('updated'),[editor,setEditor]=useState<{template?:PromptTemplate;copy?:boolean;readOnly?:boolean}|null>(null),[deleting,setDeleting]=useState<PromptTemplate|null>(null),[busy,setBusy]=useState(false),[error,setError]=useState('');
  const { query, pagination, resetPage } = usePromptDirectory({ search, category, operation, sort });
  const categories=useMemo(()=>[...new Set([category,...(query.data?.items.map(item=>item.category)??[])].filter(Boolean))],[category,query.data]);
  const refresh=async()=>{await Promise.all([client.invalidateQueries({queryKey:['prompt-templates']}),client.invalidateQueries({queryKey:['prompt-versions']})]);};
  const open=async(template:PromptTemplate,mode:'view'|'edit'|'copy'|'delete',trigger?:HTMLElement)=>{const request=++detailRequest.current;returnFocus.current=trigger??(document.activeElement as HTMLElement);setOpening(template);setError('');try{const detail=await api<PromptTemplate>(`/prompt-templates/${template.id}`);if(request!==detailRequest.current)return;if(mode==='delete')setDeleting(detail);else setEditor({template:detail,copy:mode==='copy',readOnly:mode==='view'});}catch(err){if(request===detailRequest.current)setError(errorText(err));}finally{if(request===detailRequest.current)setOpening(null);}};
  const remove=async()=>{if(!deleting)return;setBusy(true);setError('');try{await api(`/prompt-templates/${deleting.id}`,{method:'DELETE'});await refresh();setDeleting(null);}catch(err){setError(errorText(err));}finally{setBusy(false);}};
  const filtered = search || category || operation;
  return <section className="studio-directory prompts-page" aria-label="提示词">
    <ErrorMessage message={error}/>
    <div className="studio-content-toolbar prompt-toolbar">
      <label className="studio-search-field">
        <Search/>
        <Input type="search" aria-label="搜索提示词" placeholder="搜索提示词…"
          value={search} onChange={e => {setSearch(e.target.value); resetPage();}}/>
      </label>
      <Select aria-label="提示词场景筛选" value={operation} onValueChange={value => {setOperation(value); resetPage();}}>
        <option value="">全部场景</option>
        {Object.entries(promptOperations).map(([value,label]) => <option key={value} value={value}>{label}</option>)}
      </Select>
      <Select aria-label="提示词分类筛选" value={category} onValueChange={value => {setCategory(value); resetPage();}}>
        <option value="">全部分类</option>
        {categories.map(value => <option key={value} value={value}>{value}</option>)}
      </Select>
      <Select aria-label="提示词排序" value={sort} onValueChange={value => {setSort(value); resetPage();}}>
        <option value="updated">最近更新</option>
        <option value="created">最近创建</option>
        <option value="name">名称</option>
      </Select>
      <div className="prompt-toolbar-actions">
        <RefreshButton iconOnly aria-label="刷新提示词" busy={query.isFetching} onRefresh={refresh}/>
        <Button data-new-template variant="default" onClick={event => {returnFocus.current=event.currentTarget; setEditor({});}}>
          <Plus/>新建提示词
        </Button>
      </div>
    </div>
    <div className="studio-directory-scroll prompt-list-content" key={pagination.page + '/' + pagination.pageSize}>
      {query.isError ? (
        <StudioQueryError error={query.error} retry={() => query.refetch()} busy={query.isFetching}/>
      ) : query.isPending ? (
        <div className="studio-skeleton-grid studio-app-grid" role="status" aria-label="正在加载提示词">
          {[0,1,2,3].map(n => <div key={n}/>)}
        </div>
      ) : query.data?.items.length ? (
        <HoverText.Provider delayDuration={220}>
          <div className="studio-app-grid prompt-card-grid">
            {query.data.items.map(template => <PromptTemplateCard key={template.id} template={template}
              canEdit={template.canEdit ?? (actor.role==='admin' || actor.userId===template.createdByUserId)}
              onAction={(mode,trigger) => void open(template,mode,trigger)}/>)}
          </div>
        </HoverText.Provider>
      ) : (
        <div className="studio-empty-inline prompt-empty">
          {filtered ? <Search/> : <MessageSquareText/>}
          <h2>{filtered ? '没有找到符合条件的提示词' : '还没有提示词'}</h2>
          {filtered ? <Button onClick={() => {setSearch(''); setCategory(''); setOperation(''); resetPage();}}>清除筛选</Button>
            : <p>点击「新建提示词」，保存常用指令和变量。</p>}
        </div>
      )}
    </div>
    <DirectoryPagination {...pagination}/>
    <Dialog open={Boolean(opening)} onOpenChange={value=>{if(!value)cancelOpening();}}><DialogContent className="prompt-confirm-dialog" onCloseAutoFocus={event=>{event.preventDefault();if(!editor&&!deleting)restoreFocus();}}><DialogTitle>{opening?.name}</DialogTitle><DialogDescription>正在读取提示词详情…</DialogDescription><ActionStatus active label="读取中…"/><Button onClick={cancelOpening}>取消</Button></DialogContent></Dialog>{editor&&<PromptTemplateEditorDialog {...editor} onClose={()=>{setEditor(null);restoreFocus();}} onSaved={refresh}/>}<Dialog open={!!deleting} onOpenChange={value=>{if(!value&&!busy)setDeleting(null);}}><DialogContent className="prompt-confirm-dialog" onCloseAutoFocus={event=>{event.preventDefault();restoreFocus();}}><DialogTitle>删除“{deleting?.name}”？</DialogTitle><DialogDescription>{deleting?.usageCount===undefined?'尚未采集使用次数。':`该提示词已被使用 ${deleting.usageCount} 次。`}删除不会影响历史运行记录，已有版本仍将保留。</DialogDescription><ErrorMessage message={error}/><footer className="prompt-dialog-footer"><Button disabled={busy} onClick={()=>setDeleting(null)}>取消</Button><Button className="prompt-danger" loading={busy} loadingLabel="删除中…" disabled={busy} onClick={()=>void remove()}>{busy?'正在删除…':'确认删除'}</Button></footer></DialogContent></Dialog></section>;
}

const sceneIcons: Record<string, typeof FileText> = {
  chat: MessageSquareText, text: ScanText, image: Image, 'image-edit': ImagePlus,
  video: Video, tts: AudioLines, system: Settings2, agent: Bot, skill: Sparkles,
};

// Keep the full text in the DOM. Measure the rendered line only when a tooltip is requested.
function PromptLine({text, className}: {text:string; className:string}) {
  const line = useRef<HTMLSpanElement>(null);
  const [visible, setVisible] = useState(false);
  const update = (open:boolean) => {
    const node = line.current;
    setVisible(!!(open && node && node.scrollWidth > node.clientWidth));
  };

  useEffect(() => {
    if (!visible || !line.current) return;
    const observer = new ResizeObserver(() => update(true));
    observer.observe(line.current);
    return () => observer.disconnect();
  }, [visible, text]);

  return <HoverText.Root open={visible} onOpenChange={update}>
    <HoverText.Trigger asChild>
      <span className={'prompt-line ' + className} ref={line}>{text}</span>
    </HoverText.Trigger>
    <HoverText.Portal>
      <HoverText.Content className="tooltip-content prompt-line-tooltip" sideOffset={6} collisionPadding={12}>
        {text}
      </HoverText.Content>
    </HoverText.Portal>
  </HoverText.Root>;
}

export function PromptTemplateCard({template,canEdit,onAction}:{
  template:PromptTemplate;
  canEdit:boolean;
  onAction:(mode:'view'|'edit'|'copy'|'delete',trigger?:HTMLElement)=>void;
}) {
  const trigger = useRef<HTMLButtonElement>(null);
  const [menu, setMenu] = useState(false);
  const scene = template.supportedOperations[0];
  const Icon = sceneIcons[scene] ?? FileText;
  const scenes = template.supportedOperations.map(value =>
    promptOperations[value as keyof typeof promptOperations] ?? value).join(' / ');
  const choose = (mode:'edit'|'copy'|'delete') => {
    setMenu(false);
    onAction(mode, trigger.current ?? undefined);
  };

  return <article className="studio-app-card prompt-card">
    <button type="button" className="prompt-card-main" onClick={event => onAction('view', event.currentTarget)}>
      <span className="studio-card-identity">
        <span className="studio-application-icon" data-scene={scene}><Icon aria-hidden="true"/></span>
        <span className="studio-card-title-wrap">
          <PromptLine className="prompt-card-name" text={template.name}/>
          <span className="prompt-card-tags">
            {template.category && <PromptLine className="prompt-card-category" text={template.category}/>}
            {scenes && <PromptLine className="prompt-card-scenes" text={scenes}/>}
          </span>
        </span>
      </span>
      <PromptLine className="prompt-card-description" text={template.description || '暂无描述'}/>
      <span className="prompt-card-meta">
        <span><Braces aria-hidden="true"/>{template.variables.length} 个变量</span>
        <span><Clock3 aria-hidden="true"/>{formatDate(template.updatedAt)}</span>
      </span>
    </button>
    <Popover open={menu} onOpenChange={setMenu}>
      <Tooltip content="更多提示词操作">
        <PopoverTrigger asChild>
          <Button ref={trigger} className="prompt-card-more" size="icon" variant="ghost" aria-label={template.name + '的更多操作'}>
            <MoreHorizontal/>
          </Button>
        </PopoverTrigger>
      </Tooltip>
      <PopoverContent className="prompt-card-menu" align="end">
        {canEdit && <Button variant="ghost" onClick={() => choose('edit')}><Pencil/>编辑</Button>}
        <Button variant="ghost" onClick={() => choose('copy')}><Copy/>复制提示词</Button>
        {canEdit && <Button variant="ghost" className="prompt-danger" onClick={() => choose('delete')}><Trash2/>删除</Button>}
      </PopoverContent>
    </Popover>
  </article>;
}
