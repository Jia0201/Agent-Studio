import { useEffect, useRef, useState } from 'react';
import { useSearchParams } from 'react-router';
import { useQueryClient } from '@tanstack/react-query';
import * as HoverText from '@radix-ui/react-tooltip';
import { Copy, MessageSquareText, Pencil, Plus, Search, TextQuote, Trash2 } from 'lucide-react';
import {
  Button, Dialog, DialogContent, DialogTitle, DialogDescription, ErrorMessage, StudioQueryError,
  Input, Select,
} from '@/shared/ui';
import { api, errorText, type Actor } from '@/shared/api/client';
import { CardCreatedTime } from '@/shared/ui/CardCreatedTime';
import { DirectoryPagination } from '@/shared/ui/DirectoryPagination';
import { canEditPrompt, promptHref, type PromptTemplate } from '@/shared/lib/promptTypes';
import { PromptTemplateEditor } from './PromptTemplateEditor';
import { usePromptDirectory } from './usePromptDirectory';
import '@/shared/styles/prompts.css';

export function PromptTemplates({ actor, onHref }: { actor: Actor; onHref: (href: string) => void }) {
  const client = useQueryClient();
  const [params] = useSearchParams();
  const mode = params.get('mode');
  const id = params.get('id') ?? '';
  const editing = mode === 'new' || mode === 'detail' || mode === 'edit' || mode === 'copy';
  const [search, setSearch] = useState('');
  const [sort, setSort] = useState('updated');
  const [deleting, setDeleting] = useState<PromptTemplate | null>(null);
  const deletePending = useRef(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const { query, pagination, resetPage } = usePromptDirectory({ search, sort, enabled: !editing });
  const returnId = useRef('');
  useEffect(() => {
    if (editing || query.isPending || !returnId.current) return;
    const target = document.getElementById(returnId.current) ?? document.querySelector<HTMLElement>('[data-new-template]');
    target?.focus();
    returnId.current = '';
  }, [editing, query.isPending]);

  if (editing) return <PromptTemplateEditor key={mode + '/' + id} mode={mode} id={id} actor={actor} onHref={onHref}/>;

  const remove = async () => {
    if (!deleting || deletePending.current) return;
    deletePending.current = true;
    setBusy(true);
    setError('');
    try {
      await api('/prompt-templates/' + encodeURIComponent(deleting.id), { method: 'DELETE' });
      await client.invalidateQueries({ queryKey: ['prompt-templates'] });
      setDeleting(null);
    } catch (err) {
      setError(errorText(err));
    } finally {
      deletePending.current = false;
      setBusy(false);
    }
  };
  return <section className="studio-directory prompts-page" aria-label="提示词">
    <div className="studio-content-toolbar prompt-toolbar">
      <label className="studio-search-field">
        <Search/>
        <Input type="search" aria-label="搜索提示词" placeholder="搜索提示词…" maxLength={200}
          value={search} onChange={e => {setSearch(e.target.value); resetPage();}}/>
      </label>
      <Select aria-label="提示词排序" value={sort} onValueChange={value => {setSort(value); resetPage();}}>
        <option value="updated">最近更新</option>
        <option value="created">最近创建</option>
        <option value="name">名称</option>
      </Select>
      <div className="prompt-toolbar-actions">
        <Button data-new-template variant="default" onClick={() => {returnId.current = "new-prompt"; onHref(promptHref("new"));}} id="new-prompt">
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
              canEdit={canEditPrompt(template, actor)}
              onAction={action => {
                if (action === 'delete') { setError(''); setDeleting(template); return; }
                returnId.current = 'prompt-' + template.id;
                onHref(promptHref(action, template.id));
              }}/>)}
          </div>
        </HoverText.Provider>
      ) : (
        <div className="studio-empty-inline prompt-empty">
          {search ? <Search/> : <MessageSquareText/>}
          <h2>{search ? '没有找到符合条件的提示词' : '还没有提示词'}</h2>
          {search ? <Button onClick={() => {setSearch(''); resetPage();}}>清除筛选</Button>
            : <p>点击「新建提示词」，保存常用指令。</p>}
        </div>
      )}
    </div>
    {!query.isError && <DirectoryPagination {...pagination}/>}
    <Dialog open={!!deleting} onOpenChange={open => { if (!open && !busy) setDeleting(null); }}>
      <DialogContent className="prompt-confirm-dialog">
        <DialogTitle>删除“{deleting?.name}”？</DialogTitle>
        <DialogDescription>删除后，空间内所有成员都将无法再选择此模板。历史版本和运行记录会保留。</DialogDescription>
        <ErrorMessage message={error}/>
        <footer className="dialog-actions">
          <Button disabled={busy} onClick={() => setDeleting(null)}>取消</Button>
          <Button className="prompt-danger" loading={busy} loadingLabel="删除中…" onClick={remove}>确认删除</Button>
        </footer>
      </DialogContent>
    </Dialog>
  </section>;
}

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
  onAction:(mode:'detail'|'edit'|'copy'|'delete')=>void;
}) {
  return <article className="studio-app-card prompt-card">
    <button type="button" className="prompt-card-main" id={'prompt-' + template.id} onClick={() => onAction('detail')}>
      <span className="studio-card-identity">
        <span className="studio-application-icon"><TextQuote aria-hidden="true"/></span>
        <span className="studio-card-title-wrap">
          <PromptLine className="prompt-card-name" text={template.name}/>
        </span>
        {template.currentVersion > 0 && <span className="prompt-card-version" title={'版本 ' + template.currentVersion}>
          v{template.currentVersion}
        </span>}
      </span>
      <PromptLine className="prompt-card-description" text={template.description || '暂无描述'}/>
    </button>
    <footer className="directory-card-footer directory-card-footer--timed prompt-card-meta">
      <CardCreatedTime value={template.createdAt} />
      <div className="studio-card-quick-actions">
        <button type="button" className="studio-card-icon-btn" onClick={() => onAction('copy')}
          aria-label={'复制提示词 · ' + template.name} title="复制提示词"><Copy aria-hidden="true"/></button>
        {canEdit && <button type="button" className="studio-card-icon-btn" onClick={() => onAction('edit')}
          aria-label={'编辑提示词 · ' + template.name} title="编辑提示词"><Pencil aria-hidden="true"/></button>}
        <button type="button" className="studio-card-icon-btn studio-card-icon-btn--danger" onClick={() => onAction('delete')}
          aria-label={'删除提示词 · ' + template.name} title="删除提示词"><Trash2 aria-hidden="true"/></button>
      </div>
    </footer>
  </article>;
}
